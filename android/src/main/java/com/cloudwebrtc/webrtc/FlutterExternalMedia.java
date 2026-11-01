package com.cloudwebrtc.webrtc;

import com.cloudwebrtc.webrtc.audio.LocalAudioTrack;
import com.cloudwebrtc.webrtc.video.LocalVideoTrack;

import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.JavaI420Buffer;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

/**
 * Caller-owned PCM and video. The audio device module keeps its physical
 * microphone disabled ({@code setAudioRecordEnabled(false)}), so it never opens
 * an AudioRecord: {@link #onBuffer} supplies its input from a bounded queue at
 * 10 ms, with silence when the caller has nothing. One source per factory.
 */
final class FlutterExternalMedia implements JavaAudioDeviceModule.AudioBufferCallback {
  private static final int BLOCK_BYTES = 960; // 10 ms of 48 kHz mono PCM16
  private static final int CAPACITY_BYTES = 19200; // 200 ms

  private final MethodCallHandlerImpl owner;
  private final byte[] queue = new byte[CAPACITY_BYTES];
  private final Object lock = new Object();
  private int head;
  private int size;
  private long nextBlockNs;
  private long blocks;
  private long underflows;
  private long overflowDropped;
  private long flushed;
  private long peak;
  private long videoFrames;
  private long videoTimestampUs = -1;

  private MediaStream stream;
  private AudioSource audio;
  private VideoSource video;
  private AudioTrack audioTrack;
  private VideoTrack videoTrack;

  FlutterExternalMedia(MethodCallHandlerImpl owner) {
    this.owner = owner;
  }

  /** The SDK's capture thread. Without an AudioRecord nothing paces it but this. */
  @Override
  public long onBuffer(ByteBuffer buffer, int format, int channels, int rate, int bytesRead, long timestamp) {
    long now = System.nanoTime();
    if (nextBlockNs > now) LockSupport.parkNanos(nextBlockNs - now);
    now = System.nanoTime();
    nextBlockNs = Math.max(nextBlockNs + 10_000_000L, now);
    buffer.clear();
    synchronized (lock) {
      blocks++;
      if (size < buffer.capacity()) underflows++;
      for (int i = 0; i < buffer.capacity(); i++) {
        byte b = 0;
        if (size > 0) {
          b = queue[head];
          head = (head + 1) % queue.length;
          size--;
        }
        buffer.put(b);
      }
    }
    buffer.rewind();
    return now;
  }

  void handle(MethodCall call, MethodChannel.Result result) {
    try {
      switch (call.method) {
        case "externalMediaCreate":
          create(call, result);
          return;
        case "externalMediaDispose":
          dispose();
          result.success(null);
          return;
        default:
          break;
      }
      if (stream == null || !stream.getId().equals(call.argument("streamId"))) {
        result.error("external_media_closed", "Unknown external stream", null);
        return;
      }
      switch (call.method) {
        case "externalMediaAudio":
          enqueue(call, result);
          return;
        case "externalMediaVideo":
          pushVideo(call, result);
          return;
        case "externalMediaFlush":
          clear();
          result.success(null);
          return;
        case "externalMediaStats":
          result.success(stats());
          return;
        default:
          result.notImplemented();
      }
    } catch (Exception error) {
      result.error("external_media", error.toString(), null);
    }
  }

  private void create(MethodCall call, MethodChannel.Result result) {
    if (stream != null) {
      result.error("external_media_limit", "One external stream per factory is supported", null);
      return;
    }
    boolean withAudio = Boolean.TRUE.equals(call.argument("audio"));
    boolean withVideo = Boolean.TRUE.equals(call.argument("video"));
    if (!withAudio && !withVideo) {
      result.error("external_media_arguments", "At least one track required", null);
      return;
    }
    boolean processing = Boolean.TRUE.equals(call.argument("audioProcessing"));
    PeerConnectionFactory factory = owner.getPeerConnectionFactory();
    String id = UUID.randomUUID().toString();
    stream = factory.createLocalMediaStream(id);
    List<Map<String, Object>> audioTracks = new ArrayList<>();
    List<Map<String, Object>> videoTracks = new ArrayList<>();
    if (withAudio) {
      MediaConstraints constraints = new MediaConstraints();
      String on = processing ? "true" : "false";
      for (String key : new String[] {
          "googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter"}) {
        constraints.mandatory.add(new MediaConstraints.KeyValuePair(key, on));
      }
      audio = factory.createAudioSource(constraints);
      String trackId = id + "-audio";
      audioTrack = factory.createAudioTrack(trackId, audio);
      stream.addTrack(audioTrack);
      owner.putLocalTrack(trackId, new LocalAudioTrack(audioTrack));
      audioTracks.add(trackMap(trackId, "audio"));
    }
    if (withVideo) {
      video = factory.createVideoSource(false);
      video.getCapturerObserver().onCapturerStarted(true);
      String trackId = id + "-video";
      videoTrack = factory.createVideoTrack(trackId, video);
      stream.addTrack(videoTrack);
      owner.putLocalTrack(trackId, new LocalVideoTrack(videoTrack));
      videoTracks.add(trackMap(trackId, "video"));
    }
    owner.putLocalStream(id, stream);
    videoTimestampUs = -1;
    videoFrames = 0;
    Map<String, Object> response = new HashMap<>();
    response.put("streamId", id);
    response.put("ownerTag", "local");
    response.put("audioTracks", audioTracks);
    response.put("videoTracks", videoTracks);
    response.put("renderReference", false);
    response.put("videoTimestampSource", "caller");
    result.success(response);
  }

  private static Map<String, Object> trackMap(String id, String kind) {
    Map<String, Object> track = new HashMap<>();
    track.put("id", id);
    track.put("label", "external");
    track.put("kind", kind);
    track.put("enabled", true);
    track.put("settings", new HashMap<String, Object>());
    return track;
  }

  private void enqueue(MethodCall call, MethodChannel.Result result) {
    byte[] bytes = call.argument("bytes");
    if (audioTrack == null || bytes == null || bytes.length != BLOCK_BYTES) {
      result.error("external_media_audio", "Expected480 mono48k PCM16 samples", null);
      return;
    }
    synchronized (lock) {
      for (byte b : bytes) {
        if (size == queue.length) {
          head = (head + 1) % queue.length;
          size--;
          overflowDropped++;
        }
        queue[(head + size) % queue.length] = b;
        size++;
      }
      peak = Math.max(peak, size);
    }
    result.success(null);
  }

  private void pushVideo(MethodCall call, MethodChannel.Result result) {
    byte[] bytes = call.argument("bytes");
    int width = ((Number) call.argument("width")).intValue();
    int height = ((Number) call.argument("height")).intValue();
    long timestampUs = ((Number) call.argument("timestampUs")).longValue();
    if (video == null || bytes == null || width <= 0 || height <= 0 || width > 1920 || height > 1080
        || bytes.length != width * height * 4 || timestampUs < 0
        || timestampUs > Long.MAX_VALUE / 1000 || timestampUs <= videoTimestampUs) {
      result.error("external_media_video", "Expected packed BGRA and increasing timestamp", null);
      return;
    }
    JavaI420Buffer frame = JavaI420Buffer.allocate(width, height);
    ByteBuffer y = frame.getDataY();
    ByteBuffer u = frame.getDataU();
    ByteBuffer v = frame.getDataV();
    for (int row = 0; row < height; row++) {
      for (int col = 0; col < width; col++) {
        int i = (row * width + col) * 4;
        int b = bytes[i] & 255;
        int g = bytes[i + 1] & 255;
        int r = bytes[i + 2] & 255;
        y.put(row * frame.getStrideY() + col, (byte) clip(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
        if ((row & 1) == 0 && (col & 1) == 0) {
          // Averages the 2x2 chroma block, odd edges included.
          int rr = 0;
          int gg = 0;
          int bb = 0;
          int n = 0;
          for (int dy = 0; dy < 2 && row + dy < height; dy++) {
            for (int dx = 0; dx < 2 && col + dx < width; dx++) {
              int k = ((row + dy) * width + col + dx) * 4;
              bb += bytes[k] & 255;
              gg += bytes[k + 1] & 255;
              rr += bytes[k + 2] & 255;
              n++;
            }
          }
          rr /= n;
          gg /= n;
          bb /= n;
          u.put(row / 2 * frame.getStrideU() + col / 2, (byte) clip(((-38 * rr - 74 * gg + 112 * bb + 128) >> 8) + 128));
          v.put(row / 2 * frame.getStrideV() + col / 2, (byte) clip(((112 * rr - 94 * gg - 18 * bb + 128) >> 8) + 128));
        }
      }
    }
    VideoFrame videoFrame = new VideoFrame(frame, 0, timestampUs * 1000);
    video.getCapturerObserver().onFrameCaptured(videoFrame);
    videoFrame.release();
    videoTimestampUs = timestampUs;
    videoFrames++;
    result.success(null);
  }

  private static int clip(int n) {
    return Math.max(0, Math.min(255, n));
  }

  private void clear() {
    synchronized (lock) {
      flushed += size;
      size = 0;
      head = 0;
    }
  }

  private Map<String, Object> stats() {
    Map<String, Object> stats = new HashMap<>();
    synchronized (lock) {
      stats.put("audioBlocks", blocks);
      stats.put("captureUnderflows", underflows);
      stats.put("captureDroppedBytes", overflowDropped);
      stats.put("captureOverflowDroppedBytes", overflowDropped);
      stats.put("captureFlushedBytes", flushed);
      stats.put("captureQueuedBytes", size);
      stats.put("capturePeakQueuedBytes", peak);
      stats.put("captureQueueCapacityBytes", CAPACITY_BYTES);
    }
    stats.put("videoFrames", videoFrames);
    return stats;
  }

  void dispose() {
    if (stream != null) owner.streamDispose(stream.getId());
    if (video != null) video.getCapturerObserver().onCapturerStopped();
    if (audioTrack != null) audioTrack.dispose();
    if (videoTrack != null) videoTrack.dispose();
    if (stream != null) stream.dispose();
    if (video != null) video.dispose();
    if (audio != null) audio.dispose();
    audioTrack = null;
    videoTrack = null;
    stream = null;
    video = null;
    audio = null;
    clear();
  }
}
