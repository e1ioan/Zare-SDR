// SPDX-License-Identifier: GPL-3.0-or-later
#include "probe.h"
#include <libusb.h>
#include <fcntl.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <stdexcept>

namespace zare::rsp {
namespace {
constexpr int transfers = 8, transferBytes = 32768;
class UsbTransport final : public Transport {
public:
    explicit UsbTransport(std::atomic<bool>& cancellation) : cancel_(cancellation) {}
    ~UsbTransport() override { close(); }
    Identity open(int inputFd) override {
        if (ctx_) throw std::logic_error("USB already open");
        fd_ = fcntl(inputFd, F_DUPFD_CLOEXEC, 0);
        if (fd_ < 0) throw std::runtime_error("Cannot duplicate granted USB descriptor");
        libusb_init_option opt{}; opt.option = LIBUSB_OPTION_NO_DEVICE_DISCOVERY;
        int r = libusb_init_context(&ctx_, &opt, 1);
        if (r) throw std::runtime_error("libusb context failed: " + std::to_string(r));
        r = libusb_wrap_sys_device(ctx_, fd_, &device_);
        if (r) throw std::runtime_error("Granted USB wrap failed: " + std::to_string(r));
        libusb_device_descriptor dd{};
        if (libusb_get_device_descriptor(libusb_get_device(device_), &dd))
            throw std::runtime_error("USB device descriptor unavailable");
        Identity id{dd.idVendor, dd.idProduct, dd.bcdDevice, false};
        libusb_config_descriptor* config = nullptr;
        if (!libusb_get_active_config_descriptor(libusb_get_device(device_), &config)) {
            for (unsigned i = 0; i < config->bNumInterfaces; ++i)
                for (int a = 0; a < config->interface[i].num_altsetting; ++a) {
                    const auto& alt = config->interface[i].altsetting[a];
                    if (alt.bInterfaceNumber != 0 || alt.bAlternateSetting != 3) continue;
                    for (unsigned e = 0; e < alt.bNumEndpoints; ++e) {
                        const auto& ep = alt.endpoint[e];
                        if (ep.bEndpointAddress == 0x81 && (ep.bmAttributes & 3) == LIBUSB_TRANSFER_TYPE_BULK &&
                            ep.wMaxPacketSize == 512) id.bulk81Alt3 = true;
                    }
                }
            libusb_free_config_descriptor(config);
        }
        return id;
    }
    int control(uint8_t type, uint8_t req, uint16_t value, uint16_t index, uint8_t* data, uint16_t size) override {
        if (!device_) return LIBUSB_ERROR_NO_DEVICE;
        const int result = libusb_control_transfer(device_, type, req, value, index, data, size, 250);
        if (result < 0) errors_.fetch_add(1);
        return result;
    }
    int alternate(int setting) override {
        if (!device_ || (setting != 0 && setting != 3)) return LIBUSB_ERROR_NOT_SUPPORTED;
        if (!claimed_) {
            int r = libusb_claim_interface(device_, 0);
            if (r) return r;
            claimed_ = true;
        }
        return libusb_set_interface_alt_setting(device_, 0, setting);
    }
    void start(PacketStream& sink) override {
        if (worker_.joinable()) throw std::logic_error("USB pump already running");
        if (cancel_) throw std::runtime_error("Cancelled before USB submission");
        sink_ = &sink; stopping_.store(false); failed_.store(false); inFlight_ = 0;
        for (auto& s : slots_) {
            s.owner = this; s.cancelSent = false;
            if (!s.transfer) s.transfer = libusb_alloc_transfer(0);
            if (!s.transfer) { stop(); throw std::bad_alloc(); }
            libusb_fill_bulk_transfer(s.transfer, device_, 0x81, s.bytes.data(), transferBytes,
                                      completed, &s, 1000);
        }
        // Only the event worker submits/cancels; no cross-thread submit/cancel race.
        worker_ = std::thread([this] {
            for (auto& s : slots_) {
                if (stopping_ || cancel_ || failed_) break;
                const int r = libusb_submit_transfer(s.transfer);
                if (r) { errors_++; failed_ = true; break; }
                s.active = true; ++inFlight_;
            }
            while (inFlight_ > 0) {
                if (stopping_ || cancel_ || failed_)
                    for (auto& s : slots_) if (s.active && !s.cancelSent) {
                        s.cancelSent = true;
                        const int r = libusb_cancel_transfer(s.transfer);
                        if (r && r != LIBUSB_ERROR_NOT_FOUND) errors_++;
                    }
                timeval tv{0, 20000};
                int r = libusb_handle_events_timeout_completed(ctx_, &tv, nullptr);
                if (r && r != LIBUSB_ERROR_INTERRUPTED) { errors_++; failed_ = true; }
            }
        });
    }
    void flush(bool cleanup) override {
        std::array<uint8_t, 1024> bytes{};
        for (int i = 0; i < 32 && (cleanup || !cancel_); ++i) {
            int got = 0;
            int r = libusb_bulk_transfer(device_, 0x81, bytes.data(), bytes.size(), &got, 50);
            if (r == LIBUSB_ERROR_TIMEOUT) break;
            if (r) { errors_++; throw std::runtime_error("USB endpoint flush failed (libusb " + std::to_string(r) + ")"); }
        }
    }
    void stop() override {
        stopping_ = true;
        if (ctx_) libusb_interrupt_event_handler(ctx_);
        if (worker_.joinable()) worker_.join();
        sink_ = nullptr;
    }
    bool gone() const override { return failed_.load(); }
    uint64_t errors() const override { return errors_.load(); }
    void close() override {
        stop();
        for (auto& s : slots_) if (s.transfer) { libusb_free_transfer(s.transfer); s.transfer = nullptr; }
        if (device_) {
            if (claimed_) libusb_release_interface(device_, 0);
            libusb_close(device_); device_ = nullptr; claimed_ = false;
        }
        if (ctx_) { libusb_exit(ctx_); ctx_ = nullptr; }
        if (fd_ >= 0) { ::close(fd_); fd_ = -1; }
    }
private:
    struct Slot {
        UsbTransport* owner = nullptr;
        libusb_transfer* transfer = nullptr;
        std::array<uint8_t, transferBytes> bytes{};
        bool active = false, cancelSent = false;
    };
    static void LIBUSB_CALL completed(libusb_transfer* t) {
        auto& s = *static_cast<Slot*>(t->user_data); auto& self = *s.owner;
        s.active = false; --self.inFlight_;
        if (self.stopping_ || self.cancel_ || self.failed_) return;
        if (t->status != LIBUSB_TRANSFER_COMPLETED || t->actual_length <= 0 || t->actual_length > transferBytes) {
            self.errors_++; self.failed_ = true; return; // no concatenate across unknown byte loss
        }
        self.sink_->feed(t->buffer, size_t(t->actual_length));
        if (self.stopping_ || self.cancel_) return;
        const int r = libusb_submit_transfer(t);
        if (r) { self.errors_++; self.failed_ = true; return; }
        s.active = true; ++self.inFlight_;
    }
    std::atomic<bool>& cancel_;
    std::atomic<bool> stopping_{false}, failed_{false};
    std::atomic<uint64_t> errors_{0};
    libusb_context* ctx_ = nullptr;
    libusb_device_handle* device_ = nullptr;
    int fd_ = -1, inFlight_ = 0;
    bool claimed_ = false;
    PacketStream* sink_ = nullptr;
    std::array<Slot, transfers> slots_{};
    std::thread worker_;
};
}
std::unique_ptr<Transport> usbTransport(std::atomic<bool>& cancel) { return std::make_unique<UsbTransport>(cancel); }
}
