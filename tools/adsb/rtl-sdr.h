/* Test-only declarations to parse unused upstream USB functions. All USB
 * sections are discarded at link time. No implementation and no device access. */
#ifndef ZARE_ORACLE_RTL_DECLS
#define ZARE_ORACLE_RTL_DECLS
#include <stdint.h>
typedef struct rtlsdr_dev rtlsdr_dev_t;
uint32_t rtlsdr_get_device_count(void);
int rtlsdr_get_device_usb_strings(uint32_t,char*,char*,char*);
int rtlsdr_open(rtlsdr_dev_t**,uint32_t);
int rtlsdr_set_tuner_gain_mode(rtlsdr_dev_t*,int);
int rtlsdr_get_tuner_gains(rtlsdr_dev_t*,int*);
int rtlsdr_set_tuner_gain(rtlsdr_dev_t*,int);
int rtlsdr_set_freq_correction(rtlsdr_dev_t*,int);
int rtlsdr_set_agc_mode(rtlsdr_dev_t*,int);
int rtlsdr_set_center_freq(rtlsdr_dev_t*,uint32_t);
int rtlsdr_set_sample_rate(rtlsdr_dev_t*,uint32_t);
int rtlsdr_reset_buffer(rtlsdr_dev_t*);
int rtlsdr_get_tuner_gain(rtlsdr_dev_t*);
int rtlsdr_read_async(rtlsdr_dev_t*,void(*)(unsigned char*,uint32_t,void*),void*,uint32_t,uint32_t);
int rtlsdr_close(rtlsdr_dev_t*);
#endif
