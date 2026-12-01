// Optional Linux/JDK 17 test agent. Force GC only during separate memory
// passes.
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

public final class CostSampler {
  public static void premain(String output, Instrumentation ignored) {
    AtomicLong heapPeak = new AtomicLong();
    AtomicLong retainedRss = new AtomicLong();
    Runnable sample = () -> {
      System.gc();
      long live =
          ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
      heapPeak.accumulateAndGet(live, Math::max);
      try {
        for (String row : Files.readAllLines(Path.of("/proc/self/status"))) {
          if (row.startsWith("VmRSS:")) {
            long kib = Long.parseLong(row.trim().split("\\s+")[1]);
            retainedRss.accumulateAndGet(kib * 1024, Math::max);
          }
        }
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    };
    Thread sampler = new Thread(() -> {
      while (!Thread.currentThread().isInterrupted()) {
        sample.run();
        try {
          Thread.sleep(100);
        } catch (InterruptedException stop) {
          return;
        }
      }
    }, "signal-id-cost-sampler");
    sampler.setDaemon(true);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      sampler.interrupt();
      try {
        sampler.join();
        Files.writeString(Path.of(output),
                          heapPeak.get() + " " + retainedRss.get() + "\n");
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }));
    sampler.start();
  }
}
