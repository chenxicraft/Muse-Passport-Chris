"""Complete transcripts and long replies through the local BLE reader."""
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from urllib.parse import urlencode
from reply_cache import ReplyCache, TEXT_LIMIT, wrap_pages

ROOT = Path(__file__).resolve().parents[2]


def read(cache, page=-1, note='note'):
    return json.loads(cache.reader_page('/passport/reader?' + urlencode({'note': note, 'page': page})))


class ReaderTest(unittest.TestCase):
    def setUp(self):
        self.cache = ReplyCache()
        self.cache.begin()
        self.cache.note('note')

    def test_whole_transcript_then_reply_and_backwards(self):
        transcript = '第一句话。第二句话。第三句话。' * 30
        self.cache._row('note', 'message.user', transcript + '\n[file:audio/wav attachment]', True, '')
        first = read(self.cache)
        self.assertEqual(first['role'], 'user')
        self.assertGreater(first['pages'], 1)
        self.assertTrue(first['text'].startswith('第一句话'))
        whole = ''.join(read(self.cache, p)['text'].replace('\n', '') for p in range(first['pages']))
        self.assertEqual(whole, transcript)
        self.cache._row('reply', 'message.assistant', '回复内容' * 80, True, 'reply')
        self.assertEqual(read(self.cache)['text'], first['text'])
        answer = read(self.cache, first['pages'])
        self.assertEqual(answer['role'], 'assistant')
        self.assertEqual(answer['role_page'], 1)
        self.assertNotIn('question', answer)
        self.assertNotIn('question', read(self.cache, answer['page'] + 1))
        self.assertEqual(read(self.cache, answer['page'] - 1)['role'], 'user')
        self.assertEqual(read(self.cache, 999999)['page'], answer['pages'] - 1)

    def test_two_line_question_bubble_has_the_whole_question(self):
        transcript = '这条消息放在右边\n第二行也要完整显示'
        self.cache.note('note', transcript=transcript)
        self.cache._row('r', 'message.assistant', '看到了。', True, 'note')
        answer = read(self.cache)
        self.assertEqual(answer['role'], 'assistant')
        self.assertEqual(answer['question'], transcript)

    def test_long_reply_not_limited_by_history_or_c_caption_buffer(self):
        text = '这是中文完整长回复。' * 1500  # > 8 KB, > 1 KB
        self.cache._row('r', 'message.assistant', text, True, 'note')
        first = read(self.cache)
        self.assertGreater(first['pages'], 100)
        whole = ''.join(read(self.cache, p)['text'].replace('\n', '') for p in range(first['pages']))
        self.assertEqual(whole, text)
        for page in wrap_pages(text):
            self.assertLess(len(page.encode()), 400)
            self.assertLessEqual(len(page.splitlines()), 6)
            self.assertTrue(all(len(line) <= 12 for line in page.splitlines()))

    def test_transcript_update_after_history_cursor_advanced(self):
        self.assertEqual(read(self.cache)['pages'], 0)
        self.cache.page('/chat/history?after_seq=0')  # placeholder consumed
        self.cache._row('note', 'message.user', '完整的稍后转录', True, '')
        self.assertEqual(read(self.cache)['text'], '完整的稍后转录')

    def test_boundaries_empty_paragraphs_and_four_byte_characters(self):
        text = '😀' * 150 + '\n\n' + '中文' * 50
        pages = wrap_pages(text)
        self.assertEqual(''.join(pages).replace('\n', ''), text.replace('\n', ''))
        self.assertTrue(all(len(p.encode()) < 400 for p in pages))
        self.assertEqual(wrap_pages('ab\n\ncd', 12, 6), ['ab\n\ncd'])
        self.assertEqual(wrap_pages(''), [])
        self.assertEqual(wrap_pages('x' * 72), ['\n'.join(['x' * 12] * 6)])

    def test_new_turn_and_unrelated_reply_never_leak_into_reader(self):
        self.cache._row('other', 'message.assistant', '另一个对话', True, 'someone-else')
        self.assertEqual(read(self.cache)['pages'], 0)
        self.cache._row('r', 'message.assistant', '本轮回复', True, 'note')
        self.cache.begin()
        self.cache.note('new-note')
        self.assertFalse(read(self.cache)['ok'])
        self.assertEqual(read(self.cache, note='new-note')['pages'], 0)

    def test_long_deltas_and_explicit_overflow_notice(self):
        for n in range(200):
            self.cache.feed(json.dumps({'type': 'event', 'event': 'delta.text_append',
                'payload': {'message_id': 'r', 'text': '中文' * 100}}, ensure_ascii=False).encode() + b'\n')
        self.cache.feed(b'{"type":"event","event":"delta.message_done","payload":{"message_id":"r"}}\n')
        page = read(self.cache)
        self.assertTrue(page['truncated'])
        self.assertLessEqual(len(self.cache.rows['r']['reader_text'].encode()), TEXT_LIMIT)
        self.assertGreater(len(self.cache.rows['r']['reader_text'].encode()), 8000)
        self.assertEqual(len(self.cache.rows['r']['display_text'].encode()), 7998)

    def test_phone_history_preview_stays_small_without_losing_reader(self):
        self.cache._row('r', 'message.assistant', '中文' * 2000, True, 'note')
        data = self.cache.page('/chat/history?after_seq=1&caption=1')
        self.assertLess(len(data), 1100)
        row = json.loads(data)['result']['chat_events'][0]
        self.assertNotIn('reader_text', row)
        self.assertNotIn('truncated', row)
        self.assertGreater(read(self.cache)['pages'], 1)

    def test_production_firmware_parser_accepts_all_pages_and_rejects_bad_metadata(self):
        source = (ROOT / 'esp32/components/muse/muse_passport_reader.c').read_text()
        page_limit = next(line for line in source.splitlines() if line.startswith('#define READER_PAGE_LIMIT '))
        parser = source[source.index('static bool parse_snapshot'):source.index('static void on_frame')]
        header = (ROOT / 'esp32/components/muse/muse_passport_reader.h').read_text()
        page_type = header[header.index('enum {'):header.index('#if CONFIG_MUSE_PHONE_BRIDGE')]
        cjson_dir = ROOT / 'esp32/managed_components/espressif__cjson/cJSON'
        if not cjson_dir.exists():
            self.fail('Build ESP-IDF once before parser integration tests')
        harness = '''#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include "cJSON.h"
#undef strlcpy
#define strlcpy(dst,src,n) snprintf(dst,n,"%s",src)
''' + page_limit + '\n' + page_type + parser + '''
int main(void) {char body[1600];size_t n=fread(body,1,1599,stdin);body[n]=0;
muse_passport_page_t page={0};if(!parse_snapshot(body,&page))return 2;
fwrite(page.text,1,strlen(page.text),stdout);return 0;}
'''
        self.cache.note('note', transcript='议题备忘录\n' + '我发的内容逐行显示。\n' * 4 + '最后一句。')
        self.cache._row('r', 'message.assistant', '完整回复。' * 80, True, 'note')
        with tempfile.TemporaryDirectory() as tmp:
            c = Path(tmp) / 'reader.c'; c.write_text(harness)
            binary = Path(tmp) / 'reader'
            subprocess.run(['cc', '-std=c11', '-Wall', '-Wextra', '-Werror', '-I', str(cjson_dir),
                            str(c), str(cjson_dir / 'cJSON.c'), '-o', str(binary)], check=True, capture_output=True)
            for p in range(read(self.cache)['pages']):
                data = self.cache.reader_page('/passport/reader?note=note&page=' + str(p))
                result = subprocess.run([str(binary)], input=data, capture_output=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.decode(), json.loads(data)['text'])
            mixed = self.cache.reader_page('/passport/reader?note=note&page=1&lines=7&layout=chat')
            self.assertGreater(len(json.loads(mixed)['question'].encode()), 112)
            self.assertEqual(subprocess.run([str(binary)], input=mixed, capture_output=True).returncode, 0)
            wide_utf8 = '\n'.join(['🟦' * 10] * 11)
            self.cache._row('r', 'message.assistant', wide_utf8, True, 'note')
            tall = self.cache.reader_page('/passport/reader?note=note&page=999&cols=10&lines=11&layout=chat')
            result = subprocess.run([str(binary)], input=tall, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.decode(), wide_utf8)
            for data in (b'{', b'{"ok":false}', b'{"ok":true}',
                         json.dumps(dict(read(self.cache), page=99999)).encode(),
                         json.dumps(dict(read(self.cache), text=wide_utf8 + 'x')).encode()):
                self.assertNotEqual(subprocess.run([str(binary)], input=data, capture_output=True).returncode, 0)


class ContinuousReaderTest(unittest.TestCase):
    def chat(self, cache, page=-1, **query):
        args = {'note': 'note', 'layout': 'chat', 'page': page, 'lines': 4, **query}
        return json.loads(cache.reader_page('/passport/reader?' + urlencode(args)))

    def test_short_conversation_has_no_question_only_page(self):
        cache = ReplyCache()
        cache.note('note', transcript='这是一句提问')
        cache._row('r', 'message.assistant', '这是 Muse 的回复', True, 'note')
        visible = self.chat(cache)
        self.assertEqual((visible['page'], visible['pages']), (0, 1))
        self.assertEqual(visible['question'], '这是一句提问')
        self.assertEqual(visible['text'], '这是 Muse 的回复')
        for key_position in (-1, 0, 1):
            self.assertEqual(self.chat(cache, key_position), visible)

    def test_chat_ignores_trailing_blank_lines_and_keeps_paragraphs(self):
        cache = ReplyCache()
        cache.note('note', transcript='测试一下新版本。\n \n')
        cache._row('r', 'message.assistant', '收到。\n\n一切正常。\n  \n\n\n', True, 'note')
        visible = self.chat(cache, cols=10)
        self.assertEqual((visible['page'], visible['pages']), (0, 1))
        self.assertEqual(visible['question'], '测试一下新版本。')
        self.assertEqual(visible['text'], '收到。\n\n一切正常。')
        self.assertEqual(self.chat(cache, 100, cols=10), visible)

    def test_one_line_scroll_keeps_visible_text_across_the_speaker_boundary(self):
        cache = ReplyCache()
        question = [f'问题第{i}行' for i in range(1, 7)]
        reply = [f'回复第{i}行' for i in range(1, 8)]
        cache.note('note', transcript='\n'.join(question))
        self.assertEqual(self.chat(cache)['text'].splitlines(), question[:4])
        cache._row('r', 'message.assistant', '\n'.join(reply), True, 'note')
        opening = self.chat(cache)
        self.assertEqual(opening['question'].splitlines(), question[-2:])
        self.assertEqual(opening['text'].splitlines(), reply[:2])
        self.assertEqual(self.chat(cache, opening['page'] + 1)['text'].splitlines(), reply[:3])
        last = self.chat(cache, 1000)['page']
        for index in range(last + 1):
            window = self.chat(cache, index)
            visible = window.get('question', '').splitlines() + window['text'].splitlines()
            self.assertEqual(visible, (question + reply)[index:index + 4])
        self.assertEqual(self.chat(cache, len(question) - 1)['text'].splitlines(), reply[:3])
        speech = self.chat(cache, message='r', offset=len('\n'.join(reply[:2])) + 1)
        self.assertEqual(speech['text'].splitlines(), reply[2:6])

    def test_passport_tall_window_keeps_both_speakers_and_last_line(self):
        cache = ReplyCache()
        question = [f'我的第{i}句' for i in range(4)]
        answer = [f'回复第{i}行' for i in range(18)]
        cache.note('note', transcript='\n'.join(question))
        cache._row('r', 'message.assistant', '\n'.join(answer), True, 'note')
        all_lines = question + answer
        for index in range(len(all_lines) - 10):
            window = self.chat(cache, index, cols=10, lines=11)
            visible = window.get('question', '').splitlines() + window['text'].splitlines()
            self.assertEqual(visible, all_lines[index:index + 11])
        self.assertEqual(self.chat(cache, 999, cols=10, lines=11)['text'].splitlines(), answer[-11:])
        old = self.chat(cache, cols=10, lines=7)
        self.assertEqual(old['question'].splitlines() + old['text'].splitlines(), all_lines[:7])

    def test_scroll_window_keeps_six_lines_of_context(self):
        cache=ReplyCache();cache.begin();cache.note('note')
        text='\n'.join('第%d行内容' % n for n in range(15))
        cache.feed((json.dumps({'type':'event','event':'message.assistant','payload':{'message_id':'reply','reply_to_message_id':'note','display_text':text}},ensure_ascii=False)+'\n').encode())
        first=json.loads(cache.reader_page('/passport/reader?note=note&page=0&lines=7&stride=1'))
        second=json.loads(cache.reader_page('/passport/reader?note=note&page=1&lines=7&stride=1'))
        self.assertEqual(first['text'].splitlines()[1:], second['text'].splitlines()[:-1])
        last=json.loads(cache.reader_page('/passport/reader?note=note&page=999&lines=7&stride=1'))
        self.assertEqual(last['text'].splitlines()[-1], '第14行内容')
        self.assertEqual(len(last['text'].splitlines()), 7)
