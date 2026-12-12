import base64
import json
import queue
import struct
import threading
import time
import unittest
from passport_bridge import (Bridge, CREDENTIALS, READY, OPEN, DATA, CANCEL, RESPONSE, TOKENS,
                             ERROR, NOTIFY, muse_display_name, connection_failure, MuseConnectionError)
from musegadget.link_client import MessageDecoder, encode_message
from musegadget.noise.noise_xx import NoiseXXResponder
from musegadget.noise.framing import NoiseFrameDecoder, encode_noise_frames
from musegadget.noise.envelope import (
    decode_service_request, decode_service_frame, ServiceFrame, ApplicationResponse,
    BodyChunk, encode_service_response, ServiceResponse, encode_service_frame,
)


class Channel:
    """Real official Noise responder; a fake Muse VM, not a fake cipher."""
    def __init__(self):
        self.queue = queue.Queue()
        self.phase = 0
        self.responder = NoiseXXResponder()
        self.responder.initialize()
        self.decoder = NoiseFrameDecoder()
        self.control = MessageDecoder()
        self.requests = {}
        self.uploads = []
        self.closed = False
        self.subscription = None
        self.reply_before_ack = False

    def reply(self, frame):
        body = encode_service_response(ServiceResponse(payload=encode_service_frame(frame)))
        for plain in encode_noise_frames(body):
            self.queue.put(self.tx.encrypt_with_ad(b"", plain))

    def send(self, raw):
        if self.phase == 0:
            self.queue.put(self.responder.read_message1_and_write_message2(bytes(raw)))
            self.phase = 1
            return
        if self.phase == 1:
            self.responder.read_message3(bytes(raw))
            self.tx, self.rx = self.responder.split()
            self.phase = 2
            return
        envelope = self.decoder.decode(self.rx.decrypt_with_ad(b"", bytes(raw)))
        if envelope is None:
            return
        frame = decode_service_frame(decode_service_request(envelope).payload)
        if frame.kind == "request":
            self.requests[frame.stream_id] = [frame.value.path, bytearray(frame.value.body)]
            if frame.value.path == "/link-control":
                self.reply(ServiceFrame.response(frame.stream_id, ApplicationResponse(status=200, end_body=False)))
            elif frame.value.end_body:
                self.complete(frame.stream_id)
        elif frame.kind == "body_chunk":
            path, body = self.requests[frame.stream_id]
            if path == "/link-control":
                for message in self.control.feed(frame.value.data):
                    if message.get("method") == "link.register":
                        assert message["params"]["platform"] == "esp32"
                        self.reply(ServiceFrame.body_chunk(frame.stream_id,
                            BodyChunk(data=encode_message({"id": message["id"], "result": {"ok": True}}))))
            else:
                body.extend(frame.value.data)
                if frame.value.end_body:
                    self.complete(frame.stream_id)

    def complete(self, identifier):
        path, body = self.requests[identifier]
        if path == "/chat/subscribe":
            self.subscription = identifier
            self.reply(ServiceFrame.response(identifier, ApplicationResponse(status=200,
                body=b'{"type":"ack"}\n', end_body=False)))
            return
        if path == "/chat/stream":
            self.uploads.append(bytes(body))
            result = {"result": {"message_id": "voice-note-123"}}
        else:
            result = {"result": {"chat_events": [{"display_text": "你好，蓝牙已连接", "seq": 2}]}}
        ack = ServiceFrame.response(identifier,
            ApplicationResponse(status=200, body=json.dumps(result, ensure_ascii=False).encode(), end_body=True))
        if not self.reply_before_ack or path != "/chat/stream":
            self.reply(ack)
        if path == "/chat/stream":
            events = [
                {"type": "event", "event": "message.user", "payload": {"message_id": "voice-note-123", "display_text": "你好"}},
                {"type": "event", "event": "message.assistant", "payload": {"message_id": "assistant-456",
                    "reply_to_message_id": "assistant-456", "display_text": "你好，蓝牙已连接", "display_text_ready": True}}]
            ndjson = b"".join(json.dumps(e, ensure_ascii=False).encode() + b'\n' for e in events)
            self.reply(ServiceFrame.body_chunk(self.subscription, BodyChunk(data=ndjson)))
            if self.reply_before_ack:
                self.reply(ack)

    def receive(self):
        if self.closed:
            raise ConnectionError("closed")
        try:
            return self.queue.get(timeout=0.1)
        except queue.Empty:
            return None

    def close(self):
        self.closed = True


class Network:
    def __init__(self, expired=False):
        self.channel = Channel()
        self.expired = expired
        self.refreshed = False
        self.closed = False

    def http(self, method, url, headers, body):
        assert json.loads(headers)["X-API-Version"] == "1.0.0"
        if url.endswith("/device_token/refresh"):
            # Match the real firmware's identity_node_id(), deliberately
            # different from the pairing/discovery ID in the test credentials.
            assert json.loads(body)["device_id"] == "test-node"
            self.refreshed = True
            assert json.loads(headers)["Authorization"] == "Bearer hatch_refresh:refresh-test"
            return json.dumps({"status": 200, "body": json.dumps({"access_token": "new-access", "refresh_token": "new-refresh"})})
        if self.expired and not self.refreshed:
            return json.dumps({"status": 401, "body": "{}"})
        return json.dumps({"status": 200, "body": json.dumps({"vm_list": [{"vm_id": "test-vm", "vm_auth_token": "test-bearer", "default": True}]})})

    def open(self, url, headers):
        assert url == "wss://hatch.metaaivm.com/v1/noise?vm_id=test-vm"
        return self.channel

    def close(self):
        self.channel.close()
        self.closed = True


class Callbacks:
    def __init__(self):
        self.messages = queue.Queue()
        self.status = []
        self.speech_feedback = []
        self.recognitions = 0
        self.bridge = None
        self.pcm = bytearray()
        self.recognized = "你好，今天的安排是什么"

    def beginTranscription(self, identifier):
        self.pcm.clear()

    def feedTranscription(self, identifier, pcm):
        self.pcm.extend(pcm)

    def finishTranscription(self, identifier):
        self.recognitions += 1
        return self.recognized

    def cancelTranscription(self, identifier):
        pass

    def setStatus(self, text):
        self.status.append(text)

    def setSpeechFeedback(self, connection, identifier, state):
        self.speech_feedback.append((identifier, state))

    def sendMessage(self, kind, identifier, data):
        if kind == TOKENS:
            self.bridge.feed(TOKENS, 0, b'{"ok":true}')
        self.messages.put((kind, identifier, bytes(data)))
        return True

    def wait(self, kind, identifier=0):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            message = self.messages.get(timeout=5)
            if message[:2] == (kind, identifier):
                return message[2]
        raise TimeoutError()


class BackendTest(unittest.TestCase):
    def start(self, expired=False, notifications=False, device_hold_check=False):
        callbacks, network = Callbacks(), Network(expired)
        bridge = Bridge(callbacks, network)
        callbacks.bridge = bridge
        bridge.feed(CREDENTIALS, 0, json.dumps({"access_token": "test-access",
            "refresh_token": "hatch_refresh:refresh-test", "device_id": "test-device",
            "node_id": "test-node", "notifications": "text-v1" if notifications else "",
            "min_ptt_hold_v1": device_hold_check}).encode())
        callbacks.wait(READY)
        self.addCleanup(self.stop, bridge)
        return bridge, callbacks, network

    def stop(self, bridge):
        bridge.stop()
        bridge.thread.join(3)
        self.assertFalse(bridge.thread.is_alive())
        self.assertIsNone(bridge.credentials)

    def test_text_upload_and_unicode_response(self):
        bridge, cb, net = self.start()
        voice = json.dumps({"message": "你好", "output_modality": "text", "items": []}, separators=(",", ":"), ensure_ascii=False).encode()
        bridge.feed(OPEN, 2, b'{"verb":"POST","path":"/chat/stream","headers":[["Content-Type","application/json"]],"end":false}')
        bridge.feed(DATA, 2, b'\x00' + voice[:2000])
        bridge.feed(DATA, 2, b'\x01' + voice[2000:])
        response = cb.wait(RESPONSE, 2)
        self.assertEqual(struct.unpack_from('<hB', response), (200, 1))
        self.assertEqual(net.channel.uploads, [voice])
        for _ in range(30):
            bridge.feed(OPEN, 3, b'{"verb":"GET","path":"/chat/history?limit=1&after_seq=1","end":true}')
            reply = cb.wait(RESPONSE, 3)
            if "你好，蓝牙已连接" in reply[3:].decode():
                break
            time.sleep(0.02)
        self.assertIn("你好，蓝牙已连接", reply[3:].decode())
        self.assertFalse(any(p.startswith("/chat/history") for p, _ in net.channel.requests.values()))
        bridge.feed(OPEN, 4, b'{"verb":"GET","path":"/passport/reader?note=voice-note-123&page=-1","end":true}')
        page = cb.wait(RESPONSE, 4)
        self.assertEqual(struct.unpack_from('<hB', page), (200, 1))
        result = json.loads(page[3:])
        self.assertEqual(result['role'], 'assistant')
        self.assertEqual(result['text'], '你好，蓝牙已连接')
        self.assertEqual(result['question'], '你好')
        bridge.feed(OPEN, 5, b'{"verb":"GET","path":"/passport/reader?note=voice-note-123&page=0","end":true}')
        result = json.loads(cb.wait(RESPONSE, 5)[3:])
        self.assertEqual(result['role'], 'user')
        self.assertEqual(result['text'], '你好')
        self.assertFalse(any(p.startswith("/passport/") for p, _ in net.channel.requests.values()))

    def test_compressed_audio_becomes_only_text_through_real_noise(self):
        bridge, cb, net = self.start()
        self.record(bridge, 2, 65)
        cb.wait(RESPONSE,2)
        body=json.loads(net.channel.uploads[0])
        self.assertEqual(body, {"message": cb.recognized, "output_modality": "text", "items": []})
        self.assertEqual(bytes(cb.pcm), bytes(41600))
        self.assertEqual(cb.speech_feedback, [(2, "LISTENING"), (2, "TRANSCRIBING"), (2, "SENT")])
        self.assertEqual(cb.status[-1], "Muse 已连接")
        self.assertNotIn(b'audio/wav', net.channel.uploads[0])
        self.assertNotIn(b'data_base64', net.channel.uploads[0])

    def test_unrecognized_speech_is_never_uploaded(self):
        bridge, cb, net = self.start()
        cb.recognized = ""
        self.record(bridge, 2, 65)
        response=cb.wait(RESPONSE,2)
        self.assertEqual(struct.unpack_from('<hB',response),(422,1))
        self.assertEqual(json.loads(response[3:]),{'error':'no_speech'})
        self.assertEqual(net.channel.uploads, [])
        self.assertIsNotNone(bridge.session)
        self.assertEqual(cb.speech_feedback[-1], (2, "UNCLEAR"))
        self.assertEqual(cb.status[-1], "Muse 已连接")

    def record(self, bridge, identifier, blocks, end=True):
        bridge.feed(OPEN, identifier, b'{"verb":"POST","path":"/chat/stream","audio":"ima-adpcm-16000-v1","end":false}')
        for first in range(0, blocks, 8):
            pcm = b''.join(struct.pack('<hBHI', 0, 0, 320, seq) + bytes(160)
                           for seq in range(first, min(first + 8, blocks)))
            bridge.feed(DATA, identifier, b'\x00' + pcm)
        if end:
            bridge.feed(DATA, identifier, b'\x01')

    def test_legacy_short_audio_never_calls_recognition(self):
        bridge, cb, net = self.start()
        cb.recognized = "yeah"
        self.record(bridge, 2, 64)
        self.assertEqual(struct.unpack_from('<hB', cb.wait(RESPONSE, 2)), (422, 1))
        self.assertEqual(cb.recognitions, 0)
        self.assertEqual(net.channel.uploads, [])
        self.assertEqual(cb.speech_feedback, [(2, "LISTENING"), (2, "IDLE")])

    def test_firmware_cancel_discards_even_when_audio_already_arrived(self):
        bridge, cb, net = self.start(device_hold_check=True)
        cb.recognized = "yeah"
        self.record(bridge, 2, 49, end=False)
        bridge.feed(CANCEL, 2, b'')
        bridge.feed(OPEN, 3, b'{"verb":"GET","path":"/chat/history?after_seq=0","end":true}')
        cb.wait(RESPONSE, 3)
        self.assertEqual(cb.recognitions, 0)
        self.assertEqual(net.channel.uploads, [])
        self.assertEqual(cb.speech_feedback, [(2, "LISTENING"), (2, "IDLE")])

    def test_new_firmware_completed_press_does_not_require_legacy_padding(self):
        bridge, cb, net = self.start(device_hold_check=True)
        cb.recognized = "yeah"
        self.record(bridge, 2, 45)
        self.assertEqual(struct.unpack_from('<hB', cb.wait(RESPONSE, 2)), (200, 1))
        self.assertEqual(cb.recognitions, 1)
        self.assertEqual(json.loads(net.channel.uploads[0])["message"], "yeah")

    def test_cancelled_audio_is_never_uploaded(self):
        bridge, cb, net = self.start()
        bridge.feed(OPEN, 2, b'{"verb":"POST","path":"/chat/stream","audio":"ima-adpcm-16000-v1","end":false}')
        bridge.feed(CANCEL,2,b'')
        time.sleep(.1)
        self.assertEqual(net.channel.uploads, [])

    def test_reply_before_ack_preserves_full_question_and_never_pushes_as_inbox(self):
        bridge, cb, net = self.start(notifications=True)
        net.channel.reply_before_ack = True
        transcript = '这就是我要完整显示的提问。' * 10
        bridge.feed(OPEN, 2, b'{"verb":"POST","path":"/chat/stream","end":false}')
        bridge.feed(DATA, 2, b'\x01' + json.dumps({'message': transcript}, ensure_ascii=False).encode())
        cb.wait(RESPONSE, 2)
        with self.assertRaises(queue.Empty):
            cb.messages.get(timeout=.1)

        def reader(page, request):
            path = '/passport/reader?note=voice-note-123&page=' + str(page)
            bridge.feed(OPEN, request, json.dumps({'verb':'GET','path':path,'end':True}).encode())
            return json.loads(cb.wait(RESPONSE, request)[3:])

        first, second, answer = (reader(page, 10 + page) for page in range(3))
        self.assertEqual(first['role'], 'user')
        self.assertEqual((first['text'] + second['text']).replace('\n', ''), transcript)
        self.assertEqual(answer['text'], '你好，蓝牙已连接')
        self.assertNotIn('question', answer)

        bridge.feed(OPEN, 20, b'{"verb":"POST","path":"/chat/stream","audio":"ima-adpcm-16000-v1","end":false}')
        bridge.feed(CANCEL, 20, b'')
        self.assertEqual(reader(2, 21), answer)

        event = {'type': 'event', 'event': 'message.assistant', 'payload': {
            'message_id': 'unsolicited', 'display_text': '另一条新消息'}}
        data = json.dumps(event, ensure_ascii=False).encode() + b'\n'
        net.channel.reply(ServiceFrame.body_chunk(net.channel.subscription, BodyChunk(data=data)))
        self.assertEqual(json.loads(cb.wait(NOTIFY))['note'], 'inbox:unsolicited')
        self.assertEqual(reader(999, 22), answer)

    def test_old_audio_attachment_is_rejected(self):
        bridge, cb, net = self.start()
        bridge.feed(OPEN, 2, b'{"verb":"POST","path":"/chat/stream","end":false}')
        bridge.feed(DATA, 2, b'\x01{"message":"","items":[{"type":"file","mime_type":"audio/wav","data_base64":"AAAA"}]}')
        self.assertEqual(cb.wait(RESPONSE,2), struct.pack('<hB', -1, 1))
        self.assertEqual(net.channel.uploads, [])

    def test_proactive_message_push_is_deduplicated_and_has_full_reader(self):
        bridge, cb, net = self.start(notifications=True)
        def publish(event, **payload):
            data=(json.dumps({"type":"event","event":event,"payload":payload},ensure_ascii=False)+'\n').encode()
            net.channel.reply(ServiceFrame.body_chunk(net.channel.subscription,BodyChunk(data=data)))
        publish('delta.message_start',message_id='proactive')
        publish('delta.text_append',message_id='proactive',text='Muse，新消息到了。' * 30)
        with self.assertRaises(queue.Empty):cb.messages.get(timeout=.1)
        publish('delta.message_done',message_id='proactive')
        packet=json.loads(cb.wait(NOTIFY))
        self.assertEqual(packet['note'],'inbox:proactive')
        self.assertTrue(packet['preview'].startswith('Muse，新消息到了。'))
        self.assertLessEqual(len(packet['preview'].encode()),360)
        self.assertEqual(bridge.session.cache.note_id,'')
        bridge.feed(OPEN,40,json.dumps({'verb':'GET','path':'/passport/reader?note=inbox:proactive&page=0&stride=1','end':True}).encode())
        page=json.loads(cb.wait(RESPONSE,40)[3:])
        self.assertTrue(page['ok']);self.assertEqual(page['role'],'assistant')
        self.assertGreater(page['role_pages'],1)
        publish('delta.message_done',message_id='proactive')
        with self.assertRaises(queue.Empty):cb.messages.get(timeout=.1)

    def test_ip_name_prefers_agent_profile_over_vm_name(self):
        self.assertEqual(muse_display_name({'name':'Default VM','agent':{'display_name':'绒绒'}}),'绒绒')
        self.assertEqual(muse_display_name({'vm_auth_token':'private','vm_id':'123'}),'')
        self.assertEqual(muse_display_name({'vm_name':'internal-vm'}),'')
        self.assertEqual(muse_display_name({'name':'123e4567-e89b-12d3-a456-426614174000'}),'')

    def test_expired_token_uses_node_identity_and_commits_before_register(self):
        bridge, cb, net = self.start(expired=True)
        self.assertTrue(net.refreshed)
        self.assertEqual(bridge.credentials['refresh_token'], 'new-refresh')

    def test_disallowed_path_fails_closed(self):
        bridge, cb, net = self.start()
        bridge.feed(OPEN, 9, b'{"verb":"GET","path":"/private/unsupported","end":true}')
        self.assertEqual(cb.wait(RESPONSE, 9), struct.pack('<hB', -1, 1))
        self.assertEqual(net.channel.uploads, [])

    def failed_connection(self, network):
        callbacks = Callbacks()
        bridge = Bridge(callbacks, network)
        callbacks.bridge = bridge
        self.addCleanup(self.stop, bridge)
        bridge.feed(CREDENTIALS, 0, b'{"access_token":"test-access","node_id":"test-node"}')
        callbacks.wait(ERROR)
        return callbacks.status[-1]

    def test_api_http_failure_does_not_blame_phone_network(self):
        network = Network()
        network.http = lambda *_: json.dumps({"status": 503, "body": "service unavailable"})
        status = self.failed_connection(network)
        self.assertIn("账号信息获取", status)
        self.assertIn("HTTP 503", status)
        self.assertNotIn("检查手机网络", status)

    def test_empty_vm_list_reports_account_state(self):
        network = Network()
        network.http = lambda *_: json.dumps({"status": 200, "body": '{"vm_list":[]}'})
        status = self.failed_connection(network)
        self.assertIn("账号没有可用的 Muse VM", status)

    def test_bad_gateway_has_actionable_retry_text(self):
        network = Network()
        network.http = lambda *_: json.dumps({"status": 502, "body": "<html>Bad Gateway</html>"})
        self.assertEqual(self.failed_connection(network), "Muse 服务暂时不可用，正在自动重试")
        status = connection_failure("Muse WebSocket 连接", OSError("PASSPORT_WS_HTTP_502"))
        self.assertEqual(status, "Muse 服务暂时不可用，正在自动重试")

    def test_websocket_failure_reports_stage_and_sanitized_http_status(self):
        network = Network()
        def fail(*_):
            raise OSError("PASSPORT_WS_HTTP_403 wss://private/?token=secret-bearer")
        network.open = fail
        status = self.failed_connection(network)
        self.assertIn("WebSocket", status)
        self.assertIn("HTTP 403", status)
        self.assertNotIn("secret-bearer", status)

    def test_invalid_api_response_does_not_become_empty_account(self):
        network = Network()
        network.http = lambda *_: json.dumps({"status": 200, "body": "<html>private-token</html>"})
        status = self.failed_connection(network)
        self.assertIn("无效的 JSON", status)
        self.assertNotIn("private-token", status)


class ConnectionFailureTest(unittest.TestCase):
    def test_transport_markers_do_not_expose_raw_java_exception(self):
        status = connection_failure("Muse 账号信息获取",
            OSError("java.io.IOException: PASSPORT_NET_DNS https://private/?token=secret"))
        self.assertIn("域名解析失败", status)
        self.assertIn("VPN 分应用规则", status)
        self.assertNotIn("secret", status)

    def test_unknown_exception_and_timeout_are_safe(self):
        status = connection_failure("Muse 加密握手", ValueError("Bearer private-token"))
        self.assertIn("ValueError", status)
        self.assertNotIn("private-token", status)
        self.assertIn("超时", connection_failure("Muse 加密握手", TimeoutError()))

    def test_locally_generated_account_error_is_preserved(self):
        status = connection_failure("Muse 账号信息获取", MuseConnectionError("账号没有可用的 Muse VM"))
        self.assertIn("账号没有可用的 Muse VM", status)


if __name__ == '__main__':
    unittest.main()
