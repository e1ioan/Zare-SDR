/* Runs the production RTL open path with wrapped libusb calls; no hardware access. */
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "libusb.h"
#include "rtl-sdr.h"
int rtlsdr_open_android_fd(rtlsdr_dev_t **out, int fd);
static int failure, controls, closes, exits, resets, claims;
int __wrap_libusb_init_context(libusb_context **ctx, const struct libusb_init_option *options, int count) {
    assert(count == 1 && options[0].option == LIBUSB_OPTION_NO_DEVICE_DISCOVERY);
    *ctx=(libusb_context *)(uintptr_t)1; return 0;
}
int __wrap_libusb_wrap_sys_device(libusb_context *ctx, intptr_t fd, libusb_device_handle **handle) {
    assert(ctx && fd == 123); *handle=(libusb_device_handle *)(uintptr_t)2; return 0;
}
libusb_device *__wrap_libusb_get_device(libusb_device_handle *handle) {assert(handle);return (libusb_device *)(uintptr_t)3;}
int __wrap_libusb_get_device_descriptor(libusb_device *dev, struct libusb_device_descriptor *desc) {
    assert(dev);memset(desc,0,sizeof(*desc));desc->idVendor=0x0bda;desc->idProduct=0x2838;return 0;
}
int __wrap_libusb_kernel_driver_active(libusb_device_handle *handle, int iface) {assert(handle && iface==0);return 0;}
int __wrap_libusb_claim_interface(libusb_device_handle *handle, int iface) {assert(handle && iface==0);claims++;return 0;}
int __wrap_libusb_release_interface(libusb_device_handle *handle, int iface) {assert(handle && iface==0);return 0;}
int __wrap_libusb_control_transfer(libusb_device_handle *handle, uint8_t type, uint8_t request,
        uint16_t value, uint16_t index, unsigned char *data, uint16_t length, unsigned int timeout) {
    (void)request;(void)value;(void)index;(void)timeout;assert(handle);controls++;
    if(failure)return failure;
    if(type & LIBUSB_ENDPOINT_IN)memset(data,0,length);
    return length;
}
int __wrap_libusb_reset_device(libusb_device_handle *handle) {(void)handle;resets++;return 0;}
void __wrap_libusb_close(libusb_device_handle *handle) {assert(handle);closes++;}
void __wrap_libusb_exit(libusb_context *ctx) {assert(ctx);exits++;}
int main(void) {
    const int errors[]={LIBUSB_ERROR_TIMEOUT, LIBUSB_ERROR_NO_DEVICE, LIBUSB_ERROR_IO, LIBUSB_ERROR_PIPE};
    for(unsigned i=0;i<sizeof(errors)/sizeof(errors[0]);i++) {
        controls=closes=exits=claims=resets=0;failure=errors[i];
        rtlsdr_dev_t *dev=(rtlsdr_dev_t *)(uintptr_t)4;
        assert(rtlsdr_open_android_fd(&dev,123)==failure);
        assert(dev==NULL && controls==1 && claims==1 && closes==1 && exits==1 && resets==0);
    }
    // A fresh Start after each failed open must remain usable, with no retained native state.
    failure=0;controls=closes=exits=claims=resets=0;
    rtlsdr_dev_t *dev=NULL;
    assert(rtlsdr_open_android_fd(&dev,123)==0 && dev!=NULL);
    assert(controls>1 && claims==1 && resets==0);
    assert(rtlsdr_close(dev)==0 && closes==1 && exits==1);
    puts("PASS production Android-fd open: failed first writes close cleanly without USB port reset; fresh open/close succeeds");
}
