"""Exercise the real board adapter: middle confirms/talks, bottom navigates."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT=Path(__file__).resolve().parents[1]

class KeyPositionsTest(unittest.TestCase):
    def test_positional_press_and_release(self):
        s=(ROOT/'components/muse/boards/board_folotoy_passport.c').read_text()
        callback=s[s.index('static void button_event('):s.index('static esp_err_t init(')]
        board=(ROOT/'components/muse/muse_board.h').read_text()
        defines='\n'.join(line for line in board.splitlines() if line.startswith('#define MUSE_BTN_'))
        harness="""#include <assert.h>
#include <stddef.h>
typedef enum {BSP_BTN_UP,BSP_BTN_DOWN,BSP_BTN_OK} bsp_btn_t;
typedef enum {BSP_BTN_PRESS,BSP_BTN_CLICK,BSP_BTN_DOUBLE,BSP_BTN_LONG,BSP_BTN_RELEASE} bsp_btn_ev_t;
static unsigned s_edges;
"""+defines+'\n'+callback+"""
static void expect(bsp_btn_t key,bsp_btn_ev_t event,unsigned expected){
 s_edges=0;button_event(key,event,NULL);assert(s_edges==expected);
}
int main(void){
 expect(BSP_BTN_UP,BSP_BTN_PRESS,MUSE_BTN_PREV_PRESS);
 expect(BSP_BTN_UP,BSP_BTN_RELEASE,MUSE_BTN_PREV_RELEASE);
 expect(BSP_BTN_DOWN,BSP_BTN_PRESS,MUSE_BTN_TALK_PRESS);
 expect(BSP_BTN_DOWN,BSP_BTN_RELEASE,MUSE_BTN_TALK_RELEASE);
 expect(BSP_BTN_OK,BSP_BTN_PRESS,MUSE_BTN_AUX_PRESS);
 expect(BSP_BTN_OK,BSP_BTN_RELEASE,MUSE_BTN_AUX_RELEASE);
 expect(BSP_BTN_DOWN,BSP_BTN_CLICK,0);
 expect(BSP_BTN_OK,BSP_BTN_LONG,0);
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            source=Path(tmp)/'keys.c';source.write_text(harness)
            exe=Path(tmp)/'keys'
            subprocess.run(['cc','-std=c11','-Wall','-Wextra','-Werror',str(source),'-o',str(exe)],check=True,capture_output=True)
            subprocess.run([str(exe)],check=True,capture_output=True)
