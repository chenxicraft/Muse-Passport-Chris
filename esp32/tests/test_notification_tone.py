"""The actual alert writer is gentle, volume-controlled, and separate from reply mute."""
from pathlib import Path
import subprocess,tempfile,unittest
ROOT=Path(__file__).resolve().parents[1]
class NotificationToneTest(unittest.TestCase):
 def test_passport_tone_sets_its_own_gain_and_keeps_reply_muted(self):
  s=(ROOT/'components/muse/muse_audio.c').read_text();body=s[s.index('static esp_err_t write_mono('):s.index('float muse_audio_dbfs(')]
  harness=r'''
#include <assert.h>
#include <math.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#define MUSE_AUDIO_RATE 16000
#define MUSE_AUDIO_CHUNK 320
#define CHANNELS 2
#define CONFIG_MUSE_BOARD_FOLOTOY_PASSPORT 1
#define ESP_OK 0
#define ESP_FAIL -1
#define ESP_CODEC_DEV_OK 0
typedef int esp_err_t;
static void *s_spk;
static bool s_open = true;
static int16_t s_out_stereo[640];
static int volume=30, calls, frames, peak, gain_calls, gain, fail_at;
static bool muse_settings_speaker_on(void){return false;}
static int muse_settings_volume(void){return volume;}
static int esp_codec_dev_set_out_vol(void *handle,int wanted){
 (void)handle;gain=wanted;gain_calls++;return ESP_CODEC_DEV_OK;
}
static int esp_codec_dev_write(void *handle,void *data,int bytes){
 (void)handle;int16_t *p=data;calls++;frames+=bytes/4;
 for(int i=0;i<bytes/2;i+=2){
  assert(p[i]==p[i+1]);int n=abs(p[i]);if(n){assert(gain==100);if(n>peak)peak=n;}
 }
 if(calls==fail_at)return ESP_FAIL;
 return 0;
}
'''+body+r'''
int main(void){
 int16_t speech[20];for(int i=0;i<20;i++)speech[i]=10000;
 muse_audio_write(speech,20);assert(peak==0);
 calls=frames=0;volume=0;assert(muse_audio_notice()==ESP_OK);assert(calls==0 && frames==0 && gain_calls==0);
 volume=30;assert(muse_audio_notice()==ESP_OK);
 assert(calls==15 && frames==4800 && peak>1100 && peak<1900 && gain_calls==2 && gain==30);
 int quiet_peak=peak;
 calls=peak=frames=0;volume=70;assert(muse_audio_notice()==ESP_OK);
 assert(peak>quiet_peak*2 && peak<4500 && gain==70);
 calls=0;fail_at=3;assert(muse_audio_notice()==ESP_FAIL);assert(gain==70);
 peak=0;muse_audio_write(speech,20);assert(peak==0);
}
'''
  with tempfile.TemporaryDirectory() as tmp:
   c=Path(tmp)/'tone.c';c.write_text(harness);exe=Path(tmp)/'tone'
   r=subprocess.run(['cc','-std=gnu11','-Wall','-Wextra','-Werror',str(c),'-lm','-o',str(exe)],capture_output=True,text=True)
   self.assertEqual(r.returncode,0,r.stderr)
   r=subprocess.run([str(exe)],capture_output=True,text=True);self.assertEqual(r.returncode,0,r.stderr)
