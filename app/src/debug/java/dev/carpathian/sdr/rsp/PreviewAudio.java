// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;
import android.media.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
/** Bounded playback worker. Acquisition never waits for audio capacity. */
final class PreviewAudio implements AutoCloseable {
    private static final class Chunk { final float[] samples; final long epoch; Chunk(float[] p,long e){samples=p;epoch=e;} }
    private final ArrayBlockingQueue<Chunk> queue=new ArrayBlockingQueue<>(64);
    private final AtomicLong epoch=new AtomicLong();
    private volatile boolean closed;
    volatile String error="";
    final AtomicLong dropped=new AtomicLong();
    private final Thread worker;
    PreviewAudio(){worker=new Thread(this::run,"RSP-preview-audio");worker.start();}
    void boundary(){epoch.incrementAndGet();Chunk c;while((c=queue.poll())!=null)dropped.addAndGet(c.samples.length);}
    void offer(float[] pcm,int n){if(n==0||closed)return;float[] copy=java.util.Arrays.copyOf(pcm,n);
        if(!queue.offer(new Chunk(copy,epoch.get()))){dropped.addAndGet(n);boundary();}}
    private void run(){AudioTrack track=null;try{
        int min=AudioTrack.getMinBufferSize(50000,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_FLOAT);
        if(min<=0)throw new IllegalStateException("50 kHz float playback unsupported: "+min);
        track=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(50000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setBufferSizeInBytes(Math.max(min,20000)).setTransferMode(AudioTrack.MODE_STREAM).build();
        if(track.getState()!=AudioTrack.STATE_INITIALIZED)throw new IllegalStateException("AudioTrack init failed");
        track.play();long seen=epoch.get();
        while (!closed) {
            Chunk c = queue.poll(20, TimeUnit.MILLISECONDS);
            long current = epoch.get();
            if (current != seen) {
                track.pause();
                track.flush();
                track.play();
                seen = current;
            }
            if (c == null) continue;
            if (c.epoch != seen) {
                dropped.addAndGet(c.samples.length);
                continue;
            }
            int at=0;while(at<c.samples.length&&!closed&&c.epoch==epoch.get()){
                int n=track.write(c.samples,at,c.samples.length-at,AudioTrack.WRITE_NON_BLOCKING);
                if(n<0)throw new IllegalStateException("AudioTrack write failed: "+n);
                if(n==0)Thread.sleep(2);else at+=n;
            }
            if(at<c.samples.length&&!closed)dropped.addAndGet(c.samples.length-at);
        }
    }catch(InterruptedException ignored){Thread.currentThread().interrupt();}
    catch(RuntimeException ex){error=ex.toString();}
    finally{closed=true;queue.clear();if(track!=null){try{if(track.getState()==AudioTrack.STATE_INITIALIZED){track.pause();track.flush();}}finally{track.release();}}}}
    @Override public void close(){closed=true;worker.interrupt();try{worker.join(1000);}catch(InterruptedException e){Thread.currentThread().interrupt();}}
}
