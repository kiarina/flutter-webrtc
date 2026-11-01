package com.cloudwebrtc.webrtc;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import org.webrtc.AudioTrack;
import org.webrtc.AudioTrackSink;
import org.webrtc.MediaStreamTrack;

/** The decoded PCM of remote audio tracks, for the application to play itself. */
final class FlutterRemoteAudioTaps {
  private final MethodCallHandlerImpl owner;
  private final BinaryMessenger messenger;
  private final Map<String, Tap> taps = new HashMap<>();

  FlutterRemoteAudioTaps(MethodCallHandlerImpl owner, BinaryMessenger messenger) {
    this.owner = owner;
    this.messenger = messenger;
  }

  void handle(MethodCall call, MethodChannel.Result result) {
    String tapId = call.argument("tapId");
    if (call.method.equals("remoteAudioTapAttach")) {
      String trackId = call.argument("trackId");
      MediaStreamTrack track = owner.getRemoteTrack(trackId);
      if (!(track instanceof AudioTrack)) {
        result.error("remote_audio_tap_track", "No remote audio track", trackId);
        return;
      }
      String id = UUID.randomUUID().toString();
      taps.put(id, new Tap(id, (AudioTrack) track,
          Boolean.TRUE.equals(call.argument("silenceNativePlayout")), messenger));
      Map<String, Object> response = new HashMap<>();
      response.put("tapId", id);
      result.success(response);
      return;
    }
    Tap tap = taps.get(tapId);
    if (call.method.equals("remoteAudioTapDetach")) {
      if (tap != null) {
        tap.close();
        taps.remove(tapId);
      }
      result.success(null);
      return;
    }
    if (tap == null) {
      result.error("remote_audio_tap_closed", "Unknown remote audio tap", null);
      return;
    }
    if (call.method.equals("remoteAudioTapStats")) {
      result.success(tap.stats());
      return;
    }
    result.notImplemented();
  }

  void close() {
    for (Tap tap : taps.values()) tap.close();
    taps.clear();
  }

  /**
   * The sink runs on the SDK's audio thread and never waits: it tryLocks and
   * copies into a preallocated buffer. A thread of its own drains the buffer
   * every 10 ms and posts it to the main thread.
   */
  private static final class Tap implements AudioTrackSink, EventChannel.StreamHandler {
    private static final int MAX_BUFFERED_BYTES = 48000 * 2 * 2; // 1 s of 48 kHz stereo

    private final AudioTrack track;
    private final EventChannel channel;
    private final boolean silenced;
    private final double previousVolume;
    private final ReentrantLock lock = new ReentrantLock();
    private final byte[] buffer = new byte[MAX_BUFFERED_BYTES];
    private final HandlerThread thread = new HandlerThread("FlutterWebRTC.remoteAudioTap");
    private final Handler drainer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong callbacks = new AtomicLong();
    private final AtomicLong deliveredFrames = new AtomicLong();
    private final AtomicLong events = new AtomicLong();
    private final AtomicLong contendedFrames = new AtomicLong();
    private final AtomicLong overflowFrames = new AtomicLong();
    private final AtomicLong formatDroppedFrames = new AtomicLong();
    private final AtomicLong unsupportedFrames = new AtomicLong();
    private int count;
    private int rate;
    private int channels;
    private volatile EventChannel.EventSink sink;
    private final Runnable drainLater = new Runnable() {
      @Override
      public void run() {
        drain();
        drainer.postDelayed(this, 10);
      }
    };

    Tap(String id, AudioTrack track, boolean silence, BinaryMessenger messenger) {
      this.track = track;
      this.silenced = silence;
      this.previousVolume = track.getVolume();
      channel = new EventChannel(messenger, "FlutterWebRTC/remoteAudioTap/" + id);
      channel.setStreamHandler(this);
      thread.start();
      drainer = new Handler(thread.getLooper());
      drainer.post(drainLater);
      if (silence) track.setVolume(0); // mixer gain only; the sink still receives PCM
      track.addSink(this);
    }

    @Override
    public void onData(ByteBuffer data, int bitsPerSample, int sampleRate, int channelCount, int frames,
        long absoluteCaptureTimestampMs) {
      callbacks.incrementAndGet();
      if (bitsPerSample != 16 || channelCount <= 0) {
        unsupportedFrames.addAndGet(frames);
        return;
      }
      if (!lock.tryLock()) {
        contendedFrames.addAndGet(frames);
        return;
      }
      try {
        int bytes = frames * channelCount * 2;
        if (count > 0 && (sampleRate != rate || channelCount != channels)) {
          formatDroppedFrames.addAndGet(frames);
        } else if (count + bytes > MAX_BUFFERED_BYTES) {
          overflowFrames.addAndGet(frames);
        } else {
          rate = sampleRate;
          channels = channelCount;
          data.rewind();
          data.get(buffer, count, bytes);
          count += bytes;
        }
      } finally {
        lock.unlock();
      }
    }

    private void drain() {
      lock.lock();
      if (count == 0) {
        lock.unlock();
        return;
      }
      byte[] bytes = Arrays.copyOf(buffer, count);
      int sampleRate = rate;
      int channelCount = channels;
      count = 0;
      lock.unlock();
      int frames = bytes.length / 2 / channelCount;
      deliveredFrames.addAndGet(frames);
      events.incrementAndGet();
      main.post(() -> {
        EventChannel.EventSink target = sink;
        if (target == null) return;
        Map<String, Object> event = new HashMap<>();
        event.put("data", bytes);
        event.put("sampleRate", sampleRate);
        event.put("channels", channelCount);
        event.put("frames", frames);
        target.success(event);
      });
    }

    Map<String, Object> stats() {
      Map<String, Object> stats = new HashMap<>();
      stats.put("callbacks", callbacks.get());
      stats.put("deliveredFrames", deliveredFrames.get());
      stats.put("events", events.get());
      stats.put("contendedFrames", contendedFrames.get());
      stats.put("overflowFrames", overflowFrames.get());
      stats.put("formatDroppedFrames", formatDroppedFrames.get());
      stats.put("unsupportedFrames", unsupportedFrames.get());
      stats.put("silencedNativePlayout", silenced);
      return stats;
    }

    void close() {
      track.removeSink(this);
      if (silenced) track.setVolume(previousVolume);
      thread.quitSafely();
      channel.setStreamHandler(null);
      sink = null;
    }

    @Override
    public void onListen(Object arguments, EventChannel.EventSink events) {
      sink = events;
    }

    @Override
    public void onCancel(Object arguments) {
      sink = null;
    }
  }
}
