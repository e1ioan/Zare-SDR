# WP1a native IQ pool contract

## Producers and workers

One producer serializes pushes. Independent control owners may attach or detach
readers. A per-pool lock serializes attach, detach and stop. Destruction follows
the final reader join. Control can attach or detach
while the producer runs. Stop may close admission while the publisher is active. A push that has already
passed admission may finish. Before destroying the pool the owner must disable
the source and join or otherwise synchronize with the last push. A competing
attach returns Stopped after closure. Detaching the same ticket after Stop has joined
it is idempotent. A stale ticket after slot reuse returns InvalidHandle.
An accepting flag closes future pushes after stop begins. It cannot quiesce a
source callback already in flight. The source owns its input bytes until push
returns. It must provide the stated span and keep it readable during conversion.

The default allocation is eight slots of 16,384 complex values and six worker
records. Accepted configurations have 1–6 consumers, 1–16,384 complex samples
per slot and up to 256 slots. The minimum slot count is the configured number
of protected publications plus the consumer count plus one. The default
protects one publication, preserving the original minimum. Slot buffers and worker
records are preallocated. Conversion writes directly into the reserved slot.
Worker bookkeeping uses fixed state and stack storage. Thread creation and exit
can allocate. The pool makes no allocations, invokes no user code and takes no
mutex on push. Active workers also allocate no pool storage while processing.
Idle workers block on a private Linux/Android futex. The producer only
issues a wake syscall when a worker has armed its wait. That syscall does
not wait for a consumer to run and does not take a userspace mutex.

A consumer instance has one registration per pool. The caller must serialize
its use across pools and any access from other threads. Attach checks the
consumer specification on the control owner. FullSpan accepts no channel fields,
Channel requires positive channel Hz, finite positive bandwidth and nonzero output
rate, and Wide requires a nonzero minimum rate. These are declarations for future
routing, with no pool-level channel/rate filtering. Priority 0 uses the default
OS scheduling policy. Other requested priorities return UnsupportedPriority.
Attach can start callbacks before returning.

## History sized in time

WP1 should use `IqPool::Config::forDepth(rate, actualPushBlock, 150ms)`.
This computes `ceil(depth_ms * rate / (1000 * actualPushBlock))` protected
publications, adds one reserve per potential active lease and adds one
publication reserve. It also sets the maximum samples per slot to the
supplied block size. The factory rejects invalid inputs and a target that
would exceed the 256-slot bound. At maximum slot and block size the
IQ payload allocation is 32 MiB.

| Sample rate | Complex samples per push | Protected blocks | Total slots with six consumers | Protected time |
| --- | ---: | ---: | ---: | ---: |
| 1.024 MS/s | 16,384 | 10 | 17 | 160.000 ms |
| 2.048 MS/s | 16,384 | 19 | 26 | 152.000 ms |
| 2.000 MS/s | 4,032 | 75 | 82 | 151.200 ms |
| 5.120 MS/s | 16,384 | 47 | 54 | 150.400 ms |

If a 5.120 MS/s backend publishes 4,032 complex samples per push, its
configuration is 191 protected blocks and 198 total slots (150.413 ms).
The time guarantee is for continuous full-size pushes at the named rate.
Short pushes are accepted and each occupies one slot. Size from the actual
steady-state packetization and recompute at a rate or block-size change.
If that changes the capacity, quiesce and recreate the pool. The reserve
may retain extra history. It is outside the guaranteed time window.

## Atomic ownership proof

Each slot has a single lock-free 64-bit state containing a 56-bit publication
sequence, a closed bit and a seven-bit lease count. Sequence zero means empty.
Only the producer closes and publishes slots. A worker acquires at most one
lease at a time by CAS on the entire state. A successful CAS requires the
wanted sequence and an open slot and increments its count. The matching release
is an acq_rel decrement on the same atomic. No reader touches non-atomic slot
metadata or samples without a successful lease.

The producer's acq_rel fetch_or sets the closed bit. If the previous count is
zero, that RMW grants the producer exclusive write access. With existing
leases, the producer can write only after observing zero with an acquire load
while the slot is closed. Closing makes every stale open-state CAS fail. A CAS
that wins before the close is included in the observed count. Every state RMW
is acq_rel. The chain of RMWs on this slot carries each reader's completed
reads to the producer's acquisition of the closed zero-count state. When
reusing that state, the producer can modify the payload only after those
reads happen-before the write.

After conversion and metadata assignment, the producer opens the slot with a
release store of its new sequence and zero leases. A reader's successful CAS
acquires that release or its acq_rel RMW chain, so all sample and metadata
writes happen-before payload reads. Slot storage is never moved. The producer
then advances the global newest sequence with a release store. That store
linearizes publication to workers and initial attachments. Workers use an
acquired frontier and request only sequences at or below it. A sequence is
never moved, republished or wrapped. A close/reopen cycle that restores the
same packed value preserves the same payload lifetime. Reuse changes the
sequence, so a stale CAS cannot lease a different payload at the same address.

The producer computes a protected suffix of the configured number of
published blocks ending at the current newest publication. It first tries
the oldest observed zero-count slot outside that suffix. If a reader wins
or no candidate was observed, the producer closes only slots outside the
protected suffix. After that sweep at least one closed slot is unleased.
There are at least consumer count plus one eligible slots and at most one
lease per consumer. The suffix is untouched even when leases change
concurrently.
No new leases can enter those closed slots. A second sweep therefore finds a
zero-count slot even with adversarial reader scheduling. The producer chooses
the oldest such slot and reopens the others without touching their payload.
This is a bounded number of scans and atomic operations, with no producer CAS
retry loop. Individual workers use one CAS per attempt and treat a closed or
contended matching slot as a retry. An absent cursor at or below the acquired
frontier is permanently evicted. A worker can then select that frontier. It
accounts for the skip only after leasing the selected block.

A single stalled worker pins one slot. It does not exhaust a production pool.
The defensive Exhausted result is exercised through a test-only pin on every
slot, available only when the whole host target is built with
`SDR_IQ_POOL_TESTING`. The seam changes lease counts in addition to real leases
and requires a serialized pin/unpin pair outside push. It is absent from the
production build.

## Worker wake-up

The futex word is an aligned, lock-free 32-bit mask. Each attached worker owns
one bit and is the only thread that sets it. The worker first looks for work.
If there is none, it arms its bit with an acquire/release RMW and checks the
publication frontier and cancellation again before entering the kernel. On
successful publish, the producer stores the new frontier before clearing the
armed mask with an acquire/release exchange and waking the previous mask.
On the defensive exhaustion path it signals after reopening reserved slots.
Stop and destruction cancel all workers and wake the previous mask. Detach
clears and wakes just the targeted bit after setting its cancel flag.

If a worker arms after the signal, its acquire RMW observes that signal
directly or through the RMW release sequence and the second check observes
the new state. If it arms before the signal, the signal clears its bit.
The kernel compares the futex word before enqueuing and serializes enqueue
with wake, so a cleared bit either prevents sleep or causes wake-up. Other
workers can change their bits, causing a harmless compare mismatch or
spurious wake, and every return rechecks the predicate. The caller cannot
see its own bit wrap back to armed while asleep because only that worker can
set it. A lease CAS conflict is different from missing or closed data. A
competing reader can cause a CAS conflict without publishing, so that case
yields and retries while checking cancellation instead of waiting for IQ.

## Source clock, format and loss

The caller supplies the actual nonzero rate, nonnegative center in Hz, complex
sample index, generation and any explicit discontinuity. A block has a
positive complex count, the exact corresponding byte count and a
representable exclusive end. In a generation the clock may advance with gaps.
The rate, center, format and rail declaration are constant within it. A higher
generation may restart or continue the sample index. Older generations and
duplicate or overlapping indices are rejected, including retries of an input
already accounted for as an incoming drop. Invalid and out-of-order input
does not advance the clock or set a boundary. At publication sequence or
attempted sample capacity, Limit refuses new valid inputs without wrapping.
Generations must also never wrap within one pool lifetime.

CU8 uses (code − 127.5) / 127.5. CS16 decodes two's-complement I then Q from
unaligned little-endian bytes and divides the signed code by 32768. A signed
source using fewer meaningful bits must supply the desired scale in its
16-bit wire code, typically by left-aligning the signed word before push.
The pool does no alignment shift, rate adaptation, filtering or channelization.
CF32_LE is a reserved format code with no input method in WP1a. Full scale is
1.0 in pool units. CU8 maps to both −1 and +1. CS16 maps to −1 through
32767/32768.

One rail hit means one complex sample with either or both components equal
to a declared rail. CU8 CodeEndpoints means 0 and 255. CS16 CodeEndpoints
means −32768 and 32767. Its default is Unknown, with zero reported hits and
no known-rail denominator. DeclaredSignedCodes lets the backend specify one
negative and one positive wire-code rail. The numerical low/high fields
are used only for that kind. No inference about an ADC's saturation is made
from its storage word size.

A valid incoming drop advances the accepted input clock and increments the
drop count. The next publication carries discontinuity, even if several
drops coalesce. Source-index jumps, explicit discontinuities and generation
transitions also set the immutable block flag. An explicit discontinuity
means that the source declares a boundary that may contain loss outside
the known clock interval. A watermark carries it across eviction or an
incoming drop.

Attach samples the newest publication as its first eligible sequence, or
starts at sequence 1 if empty. It inherits no earlier loss history. The first
delivered block always reconfigures the consumer. If its first eligible
publication was overwritten before the first lease, the exact count of
skipped published blocks is known. Their sample count and clock interval
lack a delivered anchor and are reported as unknown.

After the first block, an event for a gap precedes any reconfiguration and
processing of the next block. The exact half-open missing range on the same
generation is [previous delivered end, next delivered first). That interval
is the union of source gaps, incoming drops and evicted published samples,
so overlapping reasons are counted once. The callback carries independent
published block and sample skip counts and the count of incoming drops.
Across generations there is no assumed common source clock. A skip or drop
across that boundary reports exact published skip counts, where available,
and marks loss unlocated. A retune by itself reconfigures without a gap event.
An explicit source marker can make an event partly unlocated even when it
also has a known interval. Terminal pending losses stay in producer counters
unless a later publication supplies the next endpoint.

## Shutdown and diagnostics

A handle's ticket is unique within the pool lifetime and never wraps. Handles
are scoped to their originating pool. Attach resets the record before exposing
the new ticket. Cancel is cooperative. A worker past the cancel check may
finish the entire callback group for that block. No queued blocks are drained
on cancellation. Exceptions from a worker callback release its lease and stop
only that worker. Its control owner still detaches it or stops the pool to reap
the thread. Callbacks and client destruction may not reenter control methods.

Each worker holds the pool's shared reference to its consumer. It releases
that reference on the worker before announcing exit. A last-reference
destructor can therefore cause a timeout instead of blocking the control
owner. Each attachment creates a completion future. The worker registers
its readiness with set_value_at_thread_exit, which makes the future ready
after thread-local destructors. The control owner blocks on the futures
using one shared deadline and joins ready workers. Scheduler and thread
runtime latency are not hard real-time bounded. If notification registration
throws, the worker flags the failure before abandoning the promise. The
control owner reports ExitNotificationFailed and retains that joinable worker
for blocking destruction.

Timeout leaves all unfinished workers and the pool alive. Retry detach with the
same handle or retry stop after the work has returned. Stop is terminal, even
after a timeout. Completed workers may be joined during a stop that times out
on another worker. A completed detach or stop has joined the relevant threads.
The destructor requires quiescent producer, control and diagnostics callers
and blocks until every worker exits. A permanently stuck callback or cleanup
can therefore prevent destruction indefinitely. The owner must arrange for
callbacks to finish or retain the whole pool. There is no safe force-delete
operation.

Producer counters run from construction through stop. Worker counters run
from attach through exit and remain readable through that handle until its
slot is reused. Stop counters cover waits by detach and stop, counting calls
that observed an unfinished thread and their duration and timeout count.
Snapshots use versioned atomic fields, with a single writer per group and
sequential consistency across version and payload operations. Equal even
versions enclose a coherent group. Reads retry at most four times and return
empty under contention. No cross-group instant is promised. The live watchdog
deadline is sampled independently and the ticket is checked on both sides of
a worker read. Counters saturate at 2^64 − 1. If a diagnostics group exhausts
its 2^63 − 1 snapshot versions, it retains its last snapshot to avoid version
reuse. This cap is separate from the producer publication and sample limits.

Consumer blocks and samples count successful process calls. Gap and skip
counters count what the worker detects before issuing callbacks, so a failing
callback may leave a gap without a corresponding successful block. Cancelled
and terminal unread history is outside these counters. Lag is the greatest
observed frontier-minus-cursor at acquisition. Lease time is elapsed steady
time from just after acquisition through release, including callbacks.
Completed long leases and the live overdue flag use four block durations
rounded up to nanoseconds. Diagnostics can poll those fields for watchdog
reporting. Push emits no synchronous logging. Worker CPU uses the OS thread
CPU clock, sampled after the first successful block, every 64 thereafter and
at worker exit. This covers the worker loop and callbacks up to that point.
An unavailable or failed clock is represented as empty.
