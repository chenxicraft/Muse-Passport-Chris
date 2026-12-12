"""Run real Passport gesture handlers: taps, holds, wake, menus and PTT."""
from pathlib import Path
import subprocess,tempfile,unittest
ROOT=Path(__file__).resolve().parents[1]
FAKES=r'''
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <assert.h>
#include <stdatomic.h>
#define CONFIG_MUSE_PHONE_BRIDGE 1
#define CONFIG_MUSE_BOARD_FOLOTOY_PASSPORT 1
#define pdMS_TO_TICKS(ms) (ms)
#define MUSE_MENU_DOWN 1
#define MUSE_MENU_UP 2
#define MUSE_MENU_SELECT 3
#define MUSE_BTN_TALK_PRESS 1
#define MUSE_BTN_TALK_RELEASE 2
#define MUSE_PTT_DOWN 1
#define MUSE_PTT_UP 2
#define MUSE_PTT_DISCARD 3
typedef uint32_t TickType_t;
static struct {const char *aux_button,*talk_button;} board={"DOWN","MIDDLE"};
static const typeof(board) *muse_board=&board;
enum {MUSE_MODE_IDLE, MUSE_MODE_LISTENING};
static bool s_talk_down,asleep,menu,has_page,home,confirm;
static unsigned ticks;static int steps,opens,ups,selects,homes,recordings,releases,discards;
static TickType_t xTaskGetTickCount(void){return ticks;}
static bool muse_state_asleep(void){return asleep;}
static bool muse_menu_is_open(void){return menu;}
static void muse_state_poke(void){}
static int muse_state_mode(float *seconds){(void)seconds;return MUSE_MODE_IDLE;}
static bool muse_passport_reader_page(void *out){(void)out;return has_page && !home;}
static bool muse_passport_reader_at_home(void){return home;}
static void muse_passport_reader_home(void){home=true;homes++;}
static void muse_passport_reader_step(int direction){if(home){home=false;return;}steps+=direction;}
static void muse_menu_key(int key){if(key==1){opens++;menu=true;}if(key==2)ups++;if(key==3){selects++;menu=false;}}
static void set_asleep(bool value,const char *why){(void)why;asleep=value;}
static bool muse_link_talk_press(void){return confirm;}
static void post(int kind,bool wake){(void)wake;if(kind==MUSE_PTT_DOWN)recordings++;else if(kind==MUSE_PTT_UP)releases++;else discards++;}
'''
class ReaderKeysTest(unittest.TestCase):
 def compile_run(self,body,main):
  with tempfile.TemporaryDirectory() as tmp:
   c=Path(tmp)/'keys.c';c.write_text(FAKES+body+main);exe=Path(tmp)/'keys'
   p=subprocess.run(['cc','-std=gnu11','-Wall','-Wextra','-Wno-unused-function','-Wno-unused-variable','-Werror',str(c),'-o',str(exe)],capture_output=True,text=True)
   self.assertEqual(p.returncode,0,p.stderr)
   p=subprocess.run([str(exe)],capture_output=True,text=True);self.assertEqual(p.returncode,0,p.stderr)
 def test_down_only_scrolls_and_never_opens_settings(self):
  s=(ROOT/'components/muse/muse_input.c').read_text();body=s[s.index('static void menu_button('):s.index('static void aux_key(')]
  self.compile_run(body,r'''
int main(void){
 ticks=1000;menu_button(true,true);ticks+=2000;menu_button(true,false);menu_button(false,true);assert(!opens && !steps);
 has_page=true;menu_button(true,true);assert(steps==1);ticks+=400;menu_button(true,false);assert(steps==2);
 ticks+=220;menu_button(true,false);menu_button(false,true);assert(steps==3 && !opens);
 menu=true;menu_button(true,true);menu_button(false,true);assert(opens==1 && steps==3);
 menu=false;asleep=true;menu_button(true,true);menu_button(false,true);assert(!asleep && steps==3);
 s_talk_down=true;menu_button(true,true);ticks+=1000;menu_button(true,false);menu_button(false,true);assert(steps==3);
 s_talk_down=false;home=true;asleep=true;menu_button(true,true);menu_button(false,true);assert(!home && !asleep && steps==3);
}
''')
 def test_up_tap_scrolls_hold_goes_home_and_home_tap_reopens_reply(self):
  s=(ROOT/'components/muse/muse_input.c').read_text();body=s[s.index('static void previous_key('):s.index('static void input_task(')]
  self.compile_run(body,r'''
int main(void){
 has_page=true;ticks=1000;previous_key(true,true);ticks+=80;previous_key(false,true);assert(steps==-1 && !homes);
 ticks=2000;previous_key(true,true);ticks=2699;previous_key(true,false);assert(!homes);
 ticks=2700;previous_key(true,false);previous_key(false,true);assert(homes==1 && steps==-1 && home);
 asleep=true;ticks=4000;previous_key(true,true);assert(!home && !asleep && steps==-1);
 ticks+=800;previous_key(true,false);previous_key(false,true);assert(!home && homes==1 && steps==-1);
 menu=true;ticks=5000;previous_key(true,true);ticks+=1000;previous_key(true,false);previous_key(false,true);assert(ups==1 && homes==1);
 menu=false;asleep=true;previous_key(true,true);previous_key(false,true);assert(!asleep && steps==-1);
}
''')
 def test_middle_tap_home_hold_records_and_double_tap_requests_settings(self):
  s=(ROOT/'components/muse/muse_input.c').read_text();a=s.index('static bool s_settings_requested,');b=s.index('\n#else\nstatic void talk_button',a)
  self.compile_run(s[a:b],r'''
int main(void){
 ticks=1000;talk_button(MUSE_BTN_TALK_PRESS);assert(!recordings && !muse_input_ptt_active());
 ticks=1179;talk_button(0);assert(!muse_input_ptt_active());
 ticks=1180;talk_button(0);assert(recordings==1 && muse_input_ptt_active());
 ticks=1999;talk_button(MUSE_BTN_TALK_RELEASE);assert(discards==1 && !releases && !s_talk_down && !muse_input_ptt_active());
 ticks=2000;talk_button(MUSE_BTN_TALK_PRESS);ticks=2180;talk_button(0);ticks=3000;talk_button(MUSE_BTN_TALK_RELEASE);
 assert(recordings==2 && discards==1 && releases==1);
 has_page=true;ticks=4000;talk_button(MUSE_BTN_TALK_PRESS);ticks=4050;talk_button(MUSE_BTN_TALK_RELEASE);
 ticks=4399;middle_navigation();assert(!home && homes==0);
 ticks=4400;middle_navigation();assert(home && homes==1 && recordings==2);
 home=false;ticks=5000;talk_button(MUSE_BTN_TALK_PRESS);ticks=5050;talk_button(MUSE_BTN_TALK_RELEASE);middle_navigation();
 assert(!home && !menu);
 ticks=5200;talk_button(MUSE_BTN_TALK_PRESS);ticks=5250;talk_button(MUSE_BTN_TALK_RELEASE);middle_navigation();
 assert(menu && opens==1 && homes==1 && !home && !s_settings_requested && recordings==2 && releases==1);
 ticks=6000;talk_button(MUSE_BTN_TALK_PRESS);ticks=6050;talk_button(MUSE_BTN_TALK_RELEASE);assert(selects==1 && !menu && recordings==2);
 confirm=true;ticks=7000;talk_button(MUSE_BTN_TALK_PRESS);ticks+=400;talk_button(0);talk_button(MUSE_BTN_TALK_RELEASE);assert(recordings==2);
}
''')
 def test_settings_arrows_wrap_and_middle_executes_the_selection(self):
  s=(ROOT/'components/muse/muse_menu.c').read_text()
  body=s[s.index('static void handle(muse_menu_key_t key)'):s.index('void muse_menu_key(')]
  self.compile_run(r'''
typedef int muse_menu_key_t;
enum {VIEW_CLOSED, VIEW_LIST, VIEW_STATUS, VIEW_BATTERY, VIEW_POWER, VIEW_RESET};
enum {ITEM_CLOSE, ITEM_VOLUME, ITEM_HIDDEN, ITEM_RESET, ITEM_COUNT};
static const bool s_rows[ITEM_COUNT]={true,true,false,true};
static int s_view=VIEW_CLOSED, s_sel, chosen=-1, resets;
static int s_batt_shown_us, charge_marks;
static bool s_confirm_selected;
#define MUSE_UI_TEXT(en,zh) zh
static void muse_state_set_caption(const char *text){(void)text;}
static void muse_link_reset_setup(void){resets++;}
static void muse_input_request_power_off(void){}
static void passport_battery_usage_toggle_charging(void){charge_marks++;}
static void select_confirmation(bool confirm){s_confirm_selected=confirm;}
static void show(int view){s_view=view;s_confirm_selected=false;}
static void open_menu(void){s_sel=ITEM_CLOSE;show(VIEW_LIST);}
static void muse_menu_close(void){s_view=VIEW_CLOSED;}
static void refresh(void){}
static void activate(int item){chosen=item;if(item==ITEM_RESET)show(VIEW_RESET);}
'''+body,r'''
int main(void){
 handle(MUSE_MENU_DOWN);assert(s_view==VIEW_LIST && s_sel==ITEM_CLOSE);
 handle(MUSE_MENU_UP);assert(s_sel==ITEM_RESET && chosen==-1);
 handle(MUSE_MENU_DOWN);assert(s_sel==ITEM_CLOSE && chosen==-1);
 handle(MUSE_MENU_UP);handle(MUSE_MENU_SELECT);
 assert(s_view==VIEW_RESET && resets==0);
 handle(MUSE_MENU_SELECT);assert(s_view==VIEW_RESET && resets==0);
 handle(MUSE_MENU_DOWN);assert(s_view==VIEW_LIST && resets==0);
 handle(MUSE_MENU_SELECT);assert(s_view==VIEW_RESET);
 handle(MUSE_MENU_UP);
 assert(s_view==VIEW_CLOSED && resets==1);
 s_view=VIEW_BATTERY;s_batt_shown_us=100;
 handle(MUSE_MENU_UP);assert(charge_marks==1 && s_batt_shown_us==0 && s_view==VIEW_BATTERY);
 handle(MUSE_MENU_SELECT);assert(s_view==VIEW_LIST);
}
''')
