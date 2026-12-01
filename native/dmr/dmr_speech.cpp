// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_speech.h"
#include "dmr_privacy.h"
#include <atomic>

namespace zare {
namespace {
// Independent of per-engine call numbering: retunes/new engines cannot reuse
// a retired token in this process. Binder clients also own connection currency.
std::atomic<uint64_t> nextToken{1};
}
DmrSpeechQueue::~DmrSpeechQueue() { clear(); }
void DmrSpeechQueue::clear() {
    wipe(events.data(),sizeof(events));
    length=0;
    sessions={};
}
void DmrSpeechQueue::append(DmrSpeechEvent event) {
    event.revision=generation;
    events[length++]=event;
    wipe(event.unit.bits.data(),event.unit.bits.size());
}
void DmrSpeechQueue::enable(bool value) {
    if (value==enabled) return;
    enabled=value;
    subscribed=true;
    clear();
    ++generation;
    append({});
}
void DmrSpeechQueue::reset() {
    clear();
    ++generation;
    if (subscribed) append({});
}
void DmrSpeechQueue::overflow() {
    for (size_t i=0;i<length;++i)
        if (events[i].kind==speech::EventKind::Unit) ++drops;
    reset();
}
void DmrSpeechQueue::end(int slot) {
    if (!sessions[slot].token) return;
    if (length==Capacity) {overflow();return;}
    DmrSpeechEvent event;
    event.kind=speech::EventKind::End;
    event.unit.token=sessions[slot].token;
    event.unit.ordinal=sessions[slot].ordinal;
    event.slot=slot+1;
    append(event);
    sessions[slot]={};
}
void DmrSpeechQueue::observe(int slot,uint64_t activityId) {
    if (sessions[slot].token && sessions[slot].activity!=activityId) end(slot);
}
void DmrSpeechQueue::offer(int slot,DmrSpeechEvent event) {
    if (!enabled) return;
    auto& session=sessions[slot];
    if (session.token &&
        (session.activity!=event.activityId || session.protectedVoice!=event.protectedVoice ||
         session.keyApplied!=event.keyApplied)) end(slot);
    if (length+(session.token?1:2)>Capacity) overflow();
    if (!session.token) {
        session={nextToken.fetch_add(1,std::memory_order_relaxed),0,event.activityId,
                 event.protectedVoice,event.keyApplied};
        DmrSpeechEvent start;
        start.kind=speech::EventKind::Start;
        start.unit.token=session.token;
        start.slot=slot+1;
        append(start);
    }
    event.kind=speech::EventKind::Unit;
    event.unit.token=session.token;
    event.unit.ordinal=session.ordinal++;
    append(event);
    wipe(event.unit.bits.data(),event.unit.bits.size());
}
std::vector<DmrSpeechEvent> DmrSpeechQueue::drain() {
    std::vector<DmrSpeechEvent> result(events.begin(),events.begin()+length);
    wipe(events.data(),sizeof(events));
    length=0;
    return result;
}
}
