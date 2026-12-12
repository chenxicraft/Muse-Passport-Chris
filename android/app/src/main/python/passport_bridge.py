"""Android BLE relay using the unchanged Muse SDK Noise and control protocol.

Credentials live only in memory. Rotated credentials are committed on Passport
before the bridge resumes; neither logs nor APKs contain account credentials.
"""
import asyncio
import json
import re
import struct
import threading
from uuid import UUID
from reply_cache import ReplyCache
from urllib.parse import parse_qs, urlsplit
from audio_codec import PcmUpload
from musegadget.link_client import LinkSession, DeviceDescription, Outcome
from musegadget.noise import Header

HELLO, CREDENTIALS, READY, OPEN, DATA, CANCEL, RESPONSE, ACK, TOKENS, ERROR = range(1, 11)
NOTIFY = 16
MAX_RESPONSE = 1024 * 1024
LEGACY_MIN_PCM_SAMPLES = 20800  # at 16 kHz, allow for the old firmware's pre-roll and release tail
# Protocol version, independent of the Android app's release version.
API_VERSION = "1.0.0"


def muse_display_name(vm):
    """Only inspect profile/name fields; never expose auth-token values."""
    explicit = {key: vm.get(key) for key in ("ip_name", "agent_name")}
    profiles = (vm.get(key) for key in ("agent", "profile", "muse", "personality"))
    for source in (explicit, *profiles, vm):
        if not isinstance(source, dict):
            continue
        for key in ("ip_name", "agent_name", "display_name", "name"):
            raw = source.get(key)
            if not isinstance(raw, str):
                continue
            value = " ".join(raw.split())
            if not value or len(value) > 64:
                continue
            try:
                UUID(value)
            except ValueError:
                return value.encode()[:63].decode("utf-8", errors="ignore")
    return ""


class MuseConnectionError(ConnectionError):
    """Only locally generated, credential-free descriptions may be displayed."""


class MuseGatewayError(MuseConnectionError):
    pass


def connection_failure(stage, error):
    if isinstance(error, MuseGatewayError):
        return "Muse 服务暂时不可用，正在自动重试"
    if isinstance(error, MuseConnectionError):
        reason = str(error)
    elif isinstance(error, (TimeoutError, asyncio.TimeoutError)):
        reason = "等待 Muse 响应超时"
    else:
        # Chaquopy wraps Java exceptions. Match only our fixed markers; never
        # display or log their raw text, HTTP bodies, URLs or credentials.
        raw = str(error)
        reasons = {
            "PASSPORT_NET_DNS": "域名解析失败，请检查 Muse Passport 的网络及 VPN 分应用规则",
            "PASSPORT_NET_TIMEOUT": "网络请求超时，请检查 Muse Passport 的网络及 VPN 分应用规则",
            "PASSPORT_NET_TLS": "TLS 安全连接失败，请检查手机时间及 VPN 设置",
            "PASSPORT_NET_CONNECT": "无法建立网络连接，请检查 Muse Passport 的网络及 VPN 分应用规则",
            "PASSPORT_NET_IO": "网络传输中断，请检查 Muse Passport 的网络及 VPN 分应用规则",
        }
        reason = next((text for marker, text in reasons.items() if marker in raw), None)
        if reason is None:
            match = re.search(r"PASSPORT_WS_HTTP_([1-5][0-9]{2})(?![0-9])", raw)
            if match and match[1] == "502":
                return "Muse 服务暂时不可用，正在自动重试"
            reason = "Muse WebSocket HTTP " + match[1] if match else "连接协议异常 (%s)" % type(error).__name__
    return "%s失败：%s；正在重试" % (stage, reason)


def compact(obj):
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False)


class AndroidSocket:
    def __init__(self, channel):
        self.channel = channel

    async def send(self, data):
        self.channel.send(bytes(data))

    async def recv(self):
        while True:
            value = await asyncio.to_thread(self.channel.receive)
            if value is not None:
                return bytes(value)

    async def close(self):
        self.channel.close()


class PassportDevice(DeviceDescription):
    def register_params(self):
        params = super().register_params()
        params.update(platform="esp32", model_id="esp-link", device_family="link")
        return params


class ForwardResponse:
    def __init__(self, bridge, identifier, text):
        self.bridge, self.identifier = bridge, identifier
        self.text = text
        self.received = 0
        self.status = 0
        self.ack_body = bytearray()
        self.done = asyncio.get_running_loop().create_future()

    def on_frame(self, frame):
        if self.done.done():
            return
        if frame.kind == "reset":
            status, data, end = -1, b"", True
        elif frame.kind == "response":
            status, data, end = frame.value.status, frame.value.body, frame.value.end_body
        else:
            status, data, end = 0, frame.value.data, frame.value.end_body
        self.received += len(data)
        if status:
            self.status = status
        session = self.bridge.session
        if session and session.pending is self and self.status == 200:
            if len(self.ack_body) + len(data) <= 4096:
                self.ack_body.extend(data)
            if end:
                try:
                    ack = json.loads(self.ack_body)
                    result = ack.get("result", ack)
                    note = result.get("message_id", "")
                    if note:
                        session.pending_cache.note(note, result.get("reply_to_message_id", ""), self.text)
                        session.cache = session.pending_cache
                        session.reply_ids.clear()
                        session.awaiting_reply = True
                except (ValueError, AttributeError):
                    pass  # Relay the original ACK so the firmware can report the send failure.
        if self.received > MAX_RESPONSE:
            raise ValueError("Muse response limit")
        for offset in range(0, max(1, len(data)), 1800):
            part = data[offset:offset + 1800]
            last = end and offset + len(part) >= len(data)
            self.bridge.responses.put_nowait((RESPONSE, self.identifier,
                struct.pack("<hB", status if offset == 0 else 0, int(last)) + part))
        if end:
            self.done.set_result(None)


class Subscription:
    def __init__(self, session):
        self.session = session
        self.done = asyncio.get_running_loop().create_future()
        self.ready = False
        self.done.add_done_callback(lambda f: None if f.cancelled() else f.exception())

    def on_frame(self, frame):
        if frame.kind == "reset":
            raise MuseConnectionError("Muse 重置了回复订阅")
        if frame.kind == "response":
            if frame.value.status != 200:
                if frame.value.status == 502:
                    raise MuseGatewayError()
                message = "Muse 拒绝回复订阅 (HTTP %d)" % frame.value.status
                if frame.value.status in (401, 403):
                    raise PermissionError(message)
                raise MuseConnectionError(message)
            data, end = frame.value.body, frame.value.end_body
            if not self.ready:
                self.ready = True
                capability = (bytes(self.session.bridge.callbacks.speechReady())
                              if hasattr(self.session.bridge.callbacks, "speechReady") else b"")
                profile = json.loads(capability or b"{}")
                if self.session.bridge.ip_name:
                    profile["ip_name"] = self.session.bridge.ip_name
                self.session.bridge.responses.put_nowait((READY, 0, compact(profile).encode()))
                self.session.bridge.status("Muse 已连接")
        else:
            data, end = frame.value.data, frame.value.end_body
        self.session.cache.feed(data)
        if self.session.pending_cache is not None and self.session.pending_cache is not self.session.cache:
            self.session.pending_cache.feed(data)
        self.session.inbox.feed(data)
        self.session.publish_messages()
        if end:
            raise MuseConnectionError("Muse 回复订阅已结束")


class PhoneSession(LinkSession):
    def __init__(self, bridge, **kwargs):
        super().__init__(**kwargs)
        self.bridge = bridge
        self.ids = {}
        self.cache = ReplyCache(lambda event, chars, parent_known, aliases:
            print("PassportBridge reply event=%s chars=%d parent_known=%s ack_ids=%d" %
                  (event, chars, parent_known, aliases)))
        self.inbox = ReplyCache()
        self.pending = None
        self.pending_cache = None
        self.reply_ids = set()
        self.awaiting_reply = False
        self.audio = {}

    def publish_messages(self):
        # A fast answer may finish before /chat/stream returns the question ID.
        if self.pending is not None:
            return
        related = self.cache.related_ids(False, self.reply_ids)
        completed = []
        for identifier, row in self.inbox.rows.items():
            if row["event_name"] != "message.assistant" or not row.get("finished") or not row["reader_text"].strip():
                continue
            if identifier in self.bridge.notified:
                if not self.bridge.notified[identifier]:
                    self.cache.rows.pop(identifier, None)
                continue
            own = identifier in related or (self.awaiting_reply and identifier in self.cache.rows
                                           and not row["reply_to_message_id"])
            self.bridge.notified[identifier] = own
            if own:
                self.awaiting_reply = False
                self.reply_ids.intersection_update(self.cache.rows)
                self.reply_ids.add(identifier)
                related = self.cache.related_ids(False, self.reply_ids)
            else:
                self.cache.rows.pop(identifier, None)
                completed.append(row)
        while len(self.bridge.notified) > 128:
            self.bridge.notified.pop(next(iter(self.bridge.notified)))
        if not completed or self.bridge.credentials.get("notifications") != "text-v1":
            return
        row = completed[-1]  # A burst wakes once and opens its latest message.
        identifier = row["message_id"]
        if len(("inbox:" + identifier).encode()) >= 80:
            return
        self.inbox.note_id = "inbox:" + identifier
        self.inbox.note_ids = {identifier}
        text = row.get("reader_text", row["display_text"])
        preview = text.encode()[:360].decode("utf-8", errors="ignore")
        payload = {"note": self.inbox.note_id, "preview": preview}
        if self.bridge.ip_name:
            payload["ip_name"] = self.bridge.ip_name
        self.bridge.responses.put_nowait((NOTIFY, 0, compact(payload).encode()))

    def _handle(self, message):
        # Avoid the upstream logger emitting the server's raw error object.
        if (message.get("id") == self._register_id and message.get("method") is None
                and message.get("error")):
            raise MuseConnectionError("Muse 拒绝设备注册，请检查设备的账号绑定")
        result = super()._handle(message)
        if message.get("id") == self._register_id and message.get("method") is None:
            profile = message.get("result")
            if isinstance(profile, dict):
                name = muse_display_name(profile)
                if name:
                    self.bridge.ip_name = name
            task = asyncio.create_task(self.subscribe())
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)
        return result

    async def _handshake(self, ws):
        self.bridge.connection_stage = "Muse 加密握手"
        return await super()._handshake(ws)

    async def _open_control_stream(self):
        self.bridge.connection_stage = "Muse 设备注册"
        await super()._open_control_stream()

    async def subscribe(self):
        self.bridge.connection_stage = "Muse 回复订阅"
        async with self._send_lock:
            frames = self._transport.encrypt_http_request("POST", "/chat/subscribe", b"{}",
                headers=[Header("Content-Type", "application/json"), Header("Accept", "application/x-ndjson"),
                         Header("x-app-id", "hatch-web")])
            self._requests[frames.stream_id] = Subscription(self)
            for packet in frames.frames:
                await self._ws.send(packet)

    async def command(self, kind, identifier, data):
        if self.registered_at is None:
            raise ConnectionError("Muse 尚未连接")
        if kind == OPEN:
            info = json.loads(data)
            if info.get("path", "").split("?")[0] not in ("/chat/history", "/chat/stream", "/passport/reader"):
                raise ValueError("Unsupported request path")
            if info["path"].split("?")[0] in ("/chat/history", "/passport/reader"):
                if info["verb"] != "GET":
                    raise ValueError("Local cache endpoints require GET")
                if info["path"].split("?")[0] == "/passport/reader":
                    note = parse_qs(urlsplit(info["path"]).query).get("note", [""])[0]
                    data = (self.inbox if note.startswith("inbox:") else self.cache).reader_page(info["path"])
                else:
                    data = self.cache.page(info["path"])
                for offset in range(0, len(data), 1800):
                    part = data[offset:offset + 1800]
                    await self.bridge.responses.put((RESPONSE, identifier,
                        struct.pack("<hB", 200 if offset == 0 else 0, int(offset + len(part) == len(data))) + part))
                return
            if self.pending is not None or len(self.ids) >= 4 or identifier in self.ids or identifier in self.audio:
                raise ValueError("Request limit")
            encoding = info.get("audio")
            if encoding and encoding != "ima-adpcm-16000-v1":
                raise ValueError("Unsupported audio format; update Passport Bridge")
            if encoding:
                # No Muse request exists until local ASR has produced text.
                if self.audio:
                    raise ValueError("Another recording is active")
                self.bridge.speech_feedback(identifier, "LISTENING")
                self.audio[identifier] = PcmUpload()
                return
            # Buffer plain text too, so an older sender can never forward an
            # unchecked file/audio attachment through this text-only edition.
            if info.get("end"):
                raise ValueError("Empty text request")
            if self.audio:
                raise ValueError("Another request is active")
            self.audio[identifier] = bytearray()
        elif kind == DATA:
            if identifier in self.audio:
                if not data:
                    raise ValueError("Missing audio frame")
                audio = self.audio[identifier]
                if isinstance(audio, bytearray):
                    if len(audio) + len(data) - 1 > 65536:
                        self.audio.pop(identifier, None)
                        raise ValueError("Text request limit")
                    audio.extend(data[1:])
                    if data[0]:
                        self.audio.pop(identifier, None)
                        payload = json.loads(audio)
                        if not isinstance(payload, dict) or payload.get("items") or payload.get("attachments"):
                            raise ValueError("Only text is supported")
                        text = payload.get("message")
                        if not isinstance(text, str) or not text.strip():
                            raise ValueError("Missing text")
                        await self.send_text(identifier, text.strip())
                    return
                try:
                    audio.feed(data[1:], bool(data[0]))
                    if not data[0]:
                        return
                    self.audio.pop(identifier, None)
                    has_hold_check = self.bridge.credentials.get("min_ptt_hold_v1") is True
                    if not audio.samples or (not has_hold_check and audio.samples < LEGACY_MIN_PCM_SAMPLES):
                        self.bridge.speech_feedback(identifier, "IDLE")
                        await self.bridge.responses.put((RESPONSE, identifier,
                            struct.pack("<hB", 422, 1) + b'{"error":"no_speech"}'))
                        return
                    self.bridge.speech_feedback(identifier, "TRANSCRIBING")
                    await asyncio.to_thread(self.bridge.callbacks.beginTranscription, identifier)
                    for offset in range(0, len(audio.pending), 32768):
                        pcm = bytes(audio.pending[offset:offset + 32768])
                        await asyncio.to_thread(self.bridge.callbacks.feedTranscription, identifier, pcm)
                    text = str(await asyncio.to_thread(self.bridge.callbacks.finishTranscription, identifier)).strip()
                    if not text:
                        self.bridge.speech_feedback(identifier, "UNCLEAR")
                        await self.bridge.responses.put((RESPONSE, identifier,
                            struct.pack("<hB", 422, 1) + b'{"error":"no_speech"}'))
                        return
                    await self.send_text(identifier, text)
                except BaseException as error:
                    self.audio.pop(identifier, None)
                    await asyncio.to_thread(self.bridge.callbacks.cancelTranscription, identifier)
                    self.bridge.speech_feedback(identifier, "IDLE" if isinstance(error, asyncio.CancelledError) else "ERROR")
                    raise
                return
            stream = self.ids.get(identifier)
            if not stream or not data:
                raise ConnectionError("Request already ended")
            body = data[1:]
            async with self._send_lock:
                for packet in self._transport.encrypt_body_chunk(stream, body, end_body=bool(data[0])):
                    await self._ws.send(packet)
        elif kind == CANCEL:
            stream = self.ids.pop(identifier, None)
            self.audio.pop(identifier, None)
            self.bridge.speech_feedback(identifier, "IDLE")
            await asyncio.to_thread(self.bridge.callbacks.cancelTranscription, identifier)
            if stream:
                pending = self._requests.pop(stream, None)
                if pending and not pending.done.done():
                    pending.done.cancel()
                async with self._send_lock:
                    for packet in self._transport.encrypt_reset(stream):
                        await self._ws.send(packet)

    async def send_text(self, identifier, text):
        if len(text.encode()) > 65536:
            raise ValueError("Text limit")
        body = compact({"message": text, "output_modality": "text", "items": []}).encode()
        headers = [Header("Content-Type", "application/json"), Header("x-app-id", "hatch-web")]
        async with self._send_lock:
            frames = self._transport.encrypt_http_request("POST", "/chat/stream", body, headers=headers)
            reply = ForwardResponse(self.bridge, identifier, text)
            self.pending = reply
            self.pending_cache = ReplyCache(self.cache.diagnostic)
            self.pending_cache.seq = self.cache.seq
            self.pending_cache.begin()
            self.ids[identifier] = frames.stream_id
            self._requests[frames.stream_id] = reply
            def done(future):
                if not future.cancelled():
                    future.exception()
                self.ids.pop(identifier, None)
                self._requests.pop(frames.stream_id, None)
                if self.pending is reply:
                    self.pending = self.pending_cache = None
                    self.publish_messages()
            reply.done.add_done_callback(done)
            for packet in frames.frames:
                await self._ws.send(packet)
        self.bridge.speech_feedback(identifier, "SENT")


class Bridge:
    def __init__(self, callbacks, network, connection_epoch=0):
        self.callbacks, self.network = callbacks, network
        self.connection_epoch = int(connection_epoch)
        self.loop = asyncio.new_event_loop()
        self.reconnect_muse = asyncio.Event()
        self.commands = asyncio.Queue(maxsize=32)
        self.responses = asyncio.Queue(maxsize=32)
        self.credentials = None
        self.session = None
        self.connection_task = None
        self.token_committed = None
        self.stopping = False
        self.connection_stage = "Muse 账号信息获取"
        self.ip_name = ""
        self.notified = {}
        self.thread = threading.Thread(target=self._run, daemon=True, name="MuseBridge")
        self.thread.start()

    def status(self, text):
        self.callbacks.setStatus(text)

    def speech_feedback(self, identifier, state):
        self.callbacks.setSpeechFeedback(self.connection_epoch, identifier, state)

    def feed(self, kind, identifier, data):
        # Never let Java BLE callbacks block on HTTP, TLS or Noise.
        def enqueue():
            try:
                self.commands.put_nowait((int(kind), int(identifier), bytes(data)))
            except asyncio.QueueFull:
                self.status("蓝牙接收队列已满，请重连")
                self.stop()
        self.loop.call_soon_threadsafe(enqueue)

    def stop(self):
        self.stopping = True
        def cancel():
            for task in asyncio.all_tasks(self.loop):
                task.cancel()
        self.loop.call_soon_threadsafe(cancel)

    def retry_muse(self):
        if not self.stopping:
            self.loop.call_soon_threadsafe(self.reconnect_muse.set)

    async def emit(self, kind, identifier, data):
        if not await asyncio.to_thread(self.callbacks.sendMessage, kind, identifier, bytes(data)):
            raise ConnectionError("Bluetooth disconnected")

    async def _writer(self):
        while True:
            await self.emit(*await self.responses.get())

    async def _http(self, method, path, auth, body=None):
        root = (self.credentials.get("api_url_v2") or "https://api.muse.ai").rstrip("/")
        result = json.loads(await asyncio.to_thread(self.network.http, method, root + path,
            compact({"Authorization": auth, "X-API-Version": API_VERSION, "User-Agent": "MusePassport/1.0.2"}),
            compact(body) if body is not None else ""))
        if result["status"] == 502:
            raise MuseGatewayError()
        try:
            payload = json.loads(result["body"])
        except (ValueError, KeyError):
            if result["status"] == 200:
                raise MuseConnectionError("Muse API 返回了无效的 JSON 响应") from None
            payload = {}
        if not isinstance(payload, dict):
            raise MuseConnectionError("Muse API 返回了无效的响应格式")
        return result["status"], payload

    async def _vms(self):
        self.connection_stage = "Muse 账号信息获取"
        status, payload = await self._http("GET", "/fetch_vms", "Bearer " + self.credentials["access_token"])
        if status == 401:
            raw = self.credentials.get("refresh_token", "").rsplit(":", 1)[-1]
            if not raw:
                raise PermissionError("设备配对已过期，请在 Muse App 中重新配对")
            # Device-token minting and refresh in the firmware use node_id
            # (homelink-XXXXXX). The BLE pairing device_id (hatch-link:MAC)
            # belongs to discovery/pairing and identifies a different namespace.
            node_id = self.credentials.get("node_id")
            if not isinstance(node_id, str) or not node_id:
                raise MuseConnectionError("设备信息缺少授权标识，请重连 Passport")
            body = {"device_id": node_id}
            if self.credentials.get("sdk_token"):
                body["sdk_token"] = self.credentials["sdk_token"]
            self.connection_stage = "Muse 设备凭据更新"
            code, tokens = await self._http("POST", "/device_token/refresh", "Bearer hatch_refresh:" + raw, body)
            if code != 200:
                if code in (401, 403):
                    raise PermissionError("Muse 凭据更新失败 (HTTP %d)，请在 Muse App 中检查配对" % code)
                raise MuseConnectionError("Muse 凭据更新 HTTP %d" % code)
            tokens = tokens.get("payload", tokens)
            if not isinstance(tokens, dict) or not tokens.get("access_token") or not tokens.get("refresh_token"):
                raise MuseConnectionError("Muse 凭据响应不完整")
            self.token_committed = self.loop.create_future()
            await self.emit(TOKENS, 0, compact({k: tokens[k] for k in ("access_token", "refresh_token")}).encode())
            self.connection_stage = "Passport 凭据保存"
            await asyncio.wait_for(self.token_committed, 15)
            self.credentials.update(tokens)
            self.connection_stage = "Muse 账号信息获取"
            status, payload = await self._http("GET", "/fetch_vms", "Bearer " + self.credentials["access_token"])
        if status != 200:
            raise MuseConnectionError("Muse API HTTP %d" % status)
        vm_list = payload.get("vm_list")
        if not isinstance(vm_list, list):
            raise MuseConnectionError("Muse API 响应缺少有效的 vm_list")
        candidates = [v for v in vm_list if isinstance(v, dict) and v.get("vm_id") and v.get("vm_auth_token")]
        if not candidates:
            raise MuseConnectionError("账号没有可用的 Muse VM，请在 Muse App 中检查账号状态")
        wanted = self.credentials.get("vm_id", "")
        return next((v for v in candidates if v["vm_id"] == wanted),
                    next((v for v in candidates if v.get("default")), candidates[0]))

    async def _connect(self, url, headers):
        self.connection_stage = "Muse WebSocket 连接"
        return AndroidSocket(await asyncio.to_thread(self.network.open, url, compact(headers)))

    async def _connections(self):
        delay = 2
        while not self.stopping:
            try:
                self.status("正在通过手机连接 Muse…")
                vm = await self._vms()
                self.ip_name = muse_display_name(vm)
                device = PassportDevice(self.credentials["node_id"], "FoloToy AI Passport",
                                        self.credentials.get("version", "0.1"), {})
                self.session = PhoneSession(self, noise_host=self.credentials.get("noise_host") or "hatch.metaaivm.com",
                    vm_id=vm["vm_id"], vm_auth_token=vm["vm_auth_token"], device=device,
                    run_command=lambda *_: {"error": {"code": "unsupported", "message": "Remote commands are not supported"}},
                    connect=self._connect)
                outcome = await self.session.run(asyncio.Event())
                delay = 2
                if outcome == Outcome.UNPAIRED:
                    raise PermissionError("Muse 已移除此设备，请重新配对")
                if outcome == Outcome.FORBIDDEN:
                    raise MuseConnectionError("Muse 拒绝设备会话")
                if outcome == Outcome.AUTH_REJECTED:
                    raise MuseConnectionError("Muse VM 凭据被拒绝")
                raise MuseConnectionError("Muse 会话已结束")
            except asyncio.CancelledError:
                raise
            except PermissionError as error:
                self.status(str(error))
                await self.emit(ERROR, 0, str(error).encode())
                return
            except Exception as error:
                self.status(connection_failure(self.connection_stage, error))
            finally:
                self.session = None
                self.speech_feedback(-1, "IDLE")
            await self.emit(ERROR, 0, b"MUSE CONNECTION LOST")
            try:
                await asyncio.wait_for(self.reconnect_muse.wait(), delay)
            except asyncio.TimeoutError:
                pass
            finally:
                self.reconnect_muse.clear()
            delay = min(30, delay * 2)

    async def _reader(self):
        while True:
            kind, identifier, data = await self.commands.get()
            if kind == CREDENTIALS:
                if self.credentials is not None:
                    continue
                self.credentials = json.loads(data)
                if not self.credentials.get("access_token"):
                    self.status("Passport 尚未在 Muse App 中配对")
                    continue
                self.connection_task = asyncio.create_task(self._connections())
            elif kind == TOKENS:
                if self.token_committed and not self.token_committed.done():
                    if json.loads(data).get("ok"):
                        self.token_committed.set_result(None)
                    else:
                        self.token_committed.set_exception(MuseConnectionError("Passport 无法保存更新后的凭据"))
            elif kind == 13:
                request = json.loads(data)
                cache = self.session.cache if self.session else None
                text = cache.speech_text(request.get("note", ""), request.get("message", "")) if cache else None
                if hasattr(self.callbacks, "replySpeech"):
                    self.callbacks.replySpeech(int(request["session"]), text or "", int(request["limit"]), self.connection_epoch, request.get("speech_follow") == "source-v1")
            elif kind in (OPEN, DATA, CANCEL):
                try:
                    if self.session is None:
                        raise ConnectionError("Muse disconnected")
                    await self.session.command(kind, identifier, data)
                except Exception:
                    await self.responses.put((RESPONSE, identifier, struct.pack("<hB", -1, 1)))

    def _run(self):
        asyncio.set_event_loop(self.loop)
        try:
            self.loop.run_until_complete(asyncio.gather(self._reader(), self._writer()))
        except (asyncio.CancelledError, Exception):
            if not self.stopping:
                self.status("桥接已停止，请重新连接 Passport")
        finally:
            for task in asyncio.all_tasks(self.loop):
                task.cancel()
            self.loop.run_until_complete(asyncio.gather(*asyncio.all_tasks(self.loop), return_exceptions=True))
            self.credentials = None
            self.session = None
            self.network.close()
            self.loop.close()
