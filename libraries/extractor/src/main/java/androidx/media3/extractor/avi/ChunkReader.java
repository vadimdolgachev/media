/*
 * Copyright 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.extractor.avi;

import static androidx.media3.common.C.TRACK_TYPE_AUDIO;
import static androidx.media3.common.C.TRACK_TYPE_VIDEO;
import static com.google.common.base.Preconditions.checkArgument;
import static java.lang.annotation.ElementType.TYPE_USE;

import androidx.annotation.IntDef;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.MpegAudioUtil;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import java.io.IOException;
import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;

/** Reads chunks holding sample data. */
/* package */ final class ChunkReader {
  private static final String TAG = "ChunkReader";

  /** Parser states. */
  @Documented
  @Retention(RetentionPolicy.SOURCE)
  @Target(TYPE_USE)
  @IntDef({
    CHUNK_TYPE_VIDEO_COMPRESSED,
    CHUNK_TYPE_VIDEO_UNCOMPRESSED,
    CHUNK_TYPE_AUDIO,
  })
  private @interface ChunkType {}

  private static final int INITIAL_INDEX_SIZE = 512;
  private static final int CHUNK_TYPE_VIDEO_COMPRESSED = ('d' << 16) | ('c' << 24);
  private static final int CHUNK_TYPE_VIDEO_UNCOMPRESSED = ('d' << 16) | ('b' << 24);
  private static final int CHUNK_TYPE_AUDIO = ('w' << 16) | ('b' << 24);

  private final AviStreamHeaderChunk streamHeaderChunk;
  private final TrackOutput trackOutput;

  /** The chunk id fourCC (example: `01wb`), as defined in the index and the movi. */
  private final int chunkId;

  /** Secondary chunk id. Bad muxers sometimes use an uncompressed video id (db) for key frames. */
  private final int alternativeChunkId;

  private final long durationUs;

  /** Whether this track contains MPEG audio (MP1/MP2/MP3). */
  private final boolean isMpegAudio;



  /** Running timestamp for MPEG audio frames, in microseconds. */
  private long mpegAudioTimeUs;

  /** Bytes remaining in the current MPEG audio frame. 0 means seeking a new frame. */
  private int frameRemaining;

  /** Scratch buffer for MPEG audio header detection. */
  private ParsableByteArray scratch;

  /** Reusable MPEG audio header instance. */
  private MpegAudioUtil.Header mpegAudioHeader;

  /** Anchor timestamp from AVI container for soft sync (set once after seek). */
  private long anchorTimeUs;
  /** Sample count at the time anchor was set. */
  private long anchorSamples;
  /** Total audio samples output (sample-accurate clock). */
  private long totalSamplesOutput;
  /** Samples at the start of the current chunk (for intra-chunk timestamp precision). */
  private long samplesAtChunkStart;

  private int chunkCount;
  private int currentChunkSize;
  private int bytesRemainingInCurrentChunk;

  /** Number of chunks as calculated by the index. */
  private int currentChunkIndex;

  private int indexChunkCount;
  private int indexSize;
  private long firstIndexChunkOffset;
  private long[] keyFrameOffsets;
  private int[] keyFrameIndices;

  public ChunkReader(
      int id,
      AviStreamHeaderChunk streamHeaderChunk,
      TrackOutput trackOutput,
      @Nullable String sampleMimeType) {
    this.streamHeaderChunk = streamHeaderChunk;
    @C.TrackType int trackType = streamHeaderChunk.getTrackType();
    checkArgument(trackType == TRACK_TYPE_AUDIO || trackType == TRACK_TYPE_VIDEO);
    @ChunkType
    int chunkType = trackType == TRACK_TYPE_VIDEO ? CHUNK_TYPE_VIDEO_COMPRESSED : CHUNK_TYPE_AUDIO;
    chunkId = getChunkIdFourCc(id, chunkType);
    durationUs = streamHeaderChunk.getDurationUs();
    this.trackOutput = trackOutput;
    alternativeChunkId =
        trackType == TRACK_TYPE_VIDEO ? getChunkIdFourCc(id, CHUNK_TYPE_VIDEO_UNCOMPRESSED) : -1;
    firstIndexChunkOffset = C.INDEX_UNSET;
    keyFrameOffsets = new long[INITIAL_INDEX_SIZE];
    keyFrameIndices = new int[INITIAL_INDEX_SIZE];
    chunkCount = streamHeaderChunk.length;
    isMpegAudio =
        MimeTypes.AUDIO_MPEG.equals(sampleMimeType)
            || MimeTypes.AUDIO_MPEG_L1.equals(sampleMimeType)
            || MimeTypes.AUDIO_MPEG_L2.equals(sampleMimeType);
    Log.d(TAG, "ChunkReader created: streamId=" + id + ", mimeType=" + sampleMimeType
        + ", isMpegAudio=" + isMpegAudio + ", chunkCount=" + chunkCount
        + ", durationUs=" + durationUs + ", initialFrames=" + streamHeaderChunk.initialFrames
        + ", sampleSize=" + streamHeaderChunk.sampleSize);
    if (isMpegAudio) {
      mpegAudioTimeUs = 0;
      frameRemaining = 0;
      scratch = new ParsableByteArray(8192);
      mpegAudioHeader = new MpegAudioUtil.Header();
      anchorTimeUs = C.TIME_UNSET;
      anchorSamples = 0;
      totalSamplesOutput = 0;
      samplesAtChunkStart = 0;
      Log.d(TAG, "MPEG audio initialized");
    }
  }

  public void appendIndexChunk(long offset, boolean isKeyFrame) {
    if (firstIndexChunkOffset == C.INDEX_UNSET) {
      firstIndexChunkOffset = offset;
    }
    if (isKeyFrame) {
      if (indexSize == keyFrameIndices.length) {
        keyFrameOffsets = Arrays.copyOf(keyFrameOffsets, keyFrameOffsets.length * 3 / 2);
        keyFrameIndices = Arrays.copyOf(keyFrameIndices, keyFrameIndices.length * 3 / 2);
      }
      keyFrameOffsets[indexSize] = offset;
      keyFrameIndices[indexSize] = indexChunkCount;
      indexSize++;
    }
    indexChunkCount++;
    Log.d(TAG, "appendIndexChunk: offset=" + offset + ", isKeyFrame=" + isKeyFrame
        + ", indexSize=" + indexSize + ", indexChunkCount=" + indexChunkCount);
  }

  public void advanceCurrentChunk() {
    currentChunkIndex++;
  }

  public long getCurrentChunkTimestampUs() {
    return getChunkTimestampUs(currentChunkIndex);
  }

  public long getFrameDurationUs() {
    // Average duration per chunk (frame)
    // Account for initialFrames: frames before initialFrames appear at negative times
    if (streamHeaderChunk.initialFrames == 0) {
      return Util.scaleLargeTimestamp(1, durationUs, chunkCount);
    }
    long framesInPositiveTimeline = chunkCount - streamHeaderChunk.initialFrames;
    if (framesInPositiveTimeline <= 0) {
      // All frames before time 0 - shouldn't happen, but return safe value
      return durationUs;
    }
    return Util.scaleLargeTimestamp(1, durationUs, framesInPositiveTimeline);
  }

  public void commitIndex() {
    keyFrameOffsets = Arrays.copyOf(keyFrameOffsets, indexSize);
    keyFrameIndices = Arrays.copyOf(keyFrameIndices, indexSize);
    if (isAudio() && indexSize > 0) {
      // In some files the AVI stream header chunk for audio has the number of bytes of audio in
      // dwLength instead of the number of chunks. Overwrite the chunk size to use the size of the
      // index, which should match the number of chunks because we only support formats where every
      // audio sample is a sync sample, and every sync sample should be in the index.
      Log.d(TAG, "commitIndex: correcting audio chunkCount from " + chunkCount + " to " + indexSize
          + " (sampleSize=" + streamHeaderChunk.sampleSize + ")");
      chunkCount = indexSize;
    }
  }

  public boolean handlesChunkId(int chunkId) {
    return this.chunkId == chunkId || alternativeChunkId == chunkId;
  }

  public boolean isCurrentFrameAKeyFrame() {
    return Arrays.binarySearch(keyFrameIndices, currentChunkIndex) >= 0;
  }

  public boolean isVideo() {
    return (chunkId & CHUNK_TYPE_VIDEO_COMPRESSED) == CHUNK_TYPE_VIDEO_COMPRESSED;
  }

  public boolean isAudio() {
    return (chunkId & CHUNK_TYPE_AUDIO) == CHUNK_TYPE_AUDIO;
  }

  /** Prepares for parsing a chunk with the given {@code size}. */
  public void onChunkStart(int size) {
    currentChunkSize = size;
    bytesRemainingInCurrentChunk = size;
    if (isMpegAudio) {
      samplesAtChunkStart = totalSamplesOutput;
    }
  }

  /**
   * Provides data associated to the current chunk and returns whether the full chunk has been
   * parsed.
   */
  public boolean onChunkData(ExtractorInput input) throws IOException {
    Log.d(TAG, "onChunkData: isMpegAudio=" + isMpegAudio + ", remaining=" + bytesRemainingInCurrentChunk);
    if (isMpegAudio) {
      if (mpegAudioHeader != null) {
        if (mpegAudioHeader.sampleRate > 0) {
          long expectedTimeUs = Util.scaleLargeTimestamp(
              totalSamplesOutput,
              C.MICROS_PER_SECOND,
              mpegAudioHeader.sampleRate);
          long expectedTimeUsTruncated = (totalSamplesOutput * C.MICROS_PER_SECOND)
              / mpegAudioHeader.sampleRate;

          long driftUs = mpegAudioTimeUs - expectedTimeUs;
          long precisionGainUs = expectedTimeUs - expectedTimeUsTruncated;

          // Log every ~1 second of audio (1152 samples per MP3 frame at 44100Hz = ~26ms)
          if (totalSamplesOutput % 44100 == 0 || precisionGainUs > 10000) {
            Log.d(TAG,
                "AUDIO DRIFT: sampleRate=" + mpegAudioHeader.sampleRate
                    + " chunk=" + currentChunkIndex
                    + " timeUs=" + mpegAudioTimeUs
                    + " expectedUs=" + expectedTimeUs
                    + " expectedUsTruncated=" + expectedTimeUsTruncated
                    + " precisionGainUs=" + precisionGainUs
                    + " driftUs=" + driftUs
                    + " samples=" + totalSamplesOutput
            );
          }
        }
      }
      return parseMpegAudioIncrementally(input);
    }
    bytesRemainingInCurrentChunk -=
        trackOutput.sampleData(input, bytesRemainingInCurrentChunk, false);
    boolean done = bytesRemainingInCurrentChunk == 0;
    if (done) {
      if (currentChunkSize > 0) {
        long timestampUs = getCurrentChunkTimestampUs();
        Log.d(TAG, "Output sample: chunkIndex=" + currentChunkIndex + ", timeUs=" + timestampUs
            + ", size=" + currentChunkSize + ", isKeyFrame=" + isCurrentFrameAKeyFrame());
        trackOutput.sampleMetadata(
            timestampUs,
            (isCurrentFrameAKeyFrame() ? C.BUFFER_FLAG_KEY_FRAME : 0),
            currentChunkSize,
            0,
            null);
      }
      advanceCurrentChunk();
    }
    return done;
  }


  private int readScratch(ExtractorInput input, int bytes) throws IOException {
    int toRead = Math.min(bytes, bytesRemainingInCurrentChunk);
    scratch.ensureCapacity(scratch.limit() + toRead);
    int read = input.read(scratch.getData(), scratch.limit(), toRead);
    if (read == C.RESULT_END_OF_INPUT) {
      return read;
    }
    bytesRemainingInCurrentChunk -= read;
    scratch.setLimit(scratch.limit() + read);
    return read;
  }

  private boolean findFrame(ExtractorInput input) throws IOException {
    int toRead = 4;
    while (bytesRemainingInCurrentChunk > 0 && readScratch(input, toRead) != C.RESULT_END_OF_INPUT) {
      while (scratch.bytesLeft() >= 4) {
        int headerData = scratch.peekInt();
        if (mpegAudioHeader.setForHeaderData(headerData)) {
          // Validate the parsed header values with stricter bounds
          // MP3 frame size is typically 24-2000 bytes (not 10000)
          if (mpegAudioHeader.frameSize < 24 || mpegAudioHeader.frameSize > 3000 ||
              mpegAudioHeader.sampleRate <= 0 || mpegAudioHeader.channels <= 0) {
            Log.w(TAG, "findFrame: invalid header values, frameSize=" + mpegAudioHeader.frameSize +
                  ", sampleRate=" + mpegAudioHeader.sampleRate + ", channels=" + mpegAudioHeader.channels);
            try {
              scratch.skipBytes(1);
            } catch (IllegalArgumentException e) {
              Log.e(TAG, "skipBytes failed in findFrame invalid header: position=" + scratch.getPosition() + ", limit=" + scratch.limit(), e);
              scratch.reset(0);
              return false;
            }
            continue;
          }
          frameRemaining = mpegAudioHeader.frameSize;
          Log.d(TAG, "findFrame: found frame, frameSize=" + mpegAudioHeader.frameSize +
                ", samplesPerFrame=" + mpegAudioHeader.samplesPerFrame +
                ", sampleRate=" + mpegAudioHeader.sampleRate +
                ", channels=" + mpegAudioHeader.channels);
          return true;
        }
        try {
          scratch.skipBytes(1);
        } catch (IllegalArgumentException e) {
          Log.e(TAG, "skipBytes failed in findFrame scan: position=" + scratch.getPosition() + ", limit=" + scratch.limit(), e);
          scratch.reset(0);
          return false;
        }
      }
      toRead = Math.min(bytesRemainingInCurrentChunk, 1024);
    }
    Log.d(TAG, "findFrame: no frame found, bytesRemaining=" + bytesRemainingInCurrentChunk);
    return false;
  }

  private boolean parseMpegAudioIncrementally(ExtractorInput input) throws IOException {
    Log.d(TAG, "parseMpegAudioIncrementally: chunkIndex=" + currentChunkIndex
        + ", chunkSize=" + currentChunkSize
        + ", remaining=" + bytesRemainingInCurrentChunk
        + ", frameRemaining=" + frameRemaining);

    if (currentChunkSize == 0) {
      // Empty chunk, no data to process
      Log.d(TAG, "Empty chunk, skipping");
      advanceCurrentChunk();
      return true;
    }

    while (bytesRemainingInCurrentChunk > 0) {
      // Sanity check scratch buffer state
      if (scratch.getPosition() > scratch.limit()) {
        Log.e(TAG, "scratch buffer corrupted: position=" + scratch.getPosition() + " > limit=" + scratch.limit() + ", resetting");
        scratch.reset(0);
      }
      if (frameRemaining == 0) {
        // Find next MP3 frame header
        if (!findFrame(input)) {
          // No valid header found with current data
          if (bytesRemainingInCurrentChunk == 0) {
            // Searched all remaining bytes in chunk, no frame found
            Log.w(TAG, "No MP3 frame header found in remaining chunk data");
            // Keep buffered bytes for next chunk (cross-chunk frame possibility)
            // Don't discard scratch data, just return that chunk processing is done
            break;
          } else {
            // Need more data to search for header
            Log.d(TAG, "Partial frame search, need more data");
            continue;
          }
        }
      }

      // Output frame data from scratch buffer first
      int scratchBytes = scratch.bytesLeft();
      if (scratchBytes > 0) {
        // Ensure frameRemaining is non-negative
        if (frameRemaining < 0) {
          Log.w(TAG, "frameRemaining negative: " + frameRemaining + ", resetting to 0");
          frameRemaining = 0;
        }
        // Clamp to frameRemaining to avoid writing beyond frame boundary
        int bytesToWrite = Math.min(scratchBytes, frameRemaining);
        if (bytesToWrite > 0) {
          int positionBefore = scratch.getPosition();
          trackOutput.sampleData(scratch, bytesToWrite);
          frameRemaining -= bytesToWrite;
          int positionAfter = scratch.getPosition();
          // Log if position didn't advance as expected
          if (positionAfter == positionBefore) {
            Log.d(TAG, "sampleData did not advance position, manually skipping");
            // Ensure we don't skip more bytes than available
            int bytesLeft = scratch.bytesLeft();
            if (bytesToWrite > bytesLeft) {
              Log.w(TAG, "bytesToWrite " + bytesToWrite + " > bytesLeft " + bytesLeft + ", adjusting");
              bytesToWrite = bytesLeft;
            }
            if (bytesToWrite > 0) {
              try {
                scratch.skipBytes(bytesToWrite);
              } catch (IllegalArgumentException e) {
                Log.e(TAG, "skipBytes failed: bytesToWrite=" + bytesToWrite + ", position=" + scratch.getPosition() + ", limit=" + scratch.limit() + ", bytesLeft=" + scratch.bytesLeft(), e);
                // Reset scratch to avoid further errors
                scratch.reset(0);
              }
            }
          } else if (positionAfter != positionBefore + bytesToWrite) {
            Log.w(TAG, "sampleData advanced position by " + (positionAfter - positionBefore) + " expected " + bytesToWrite);
          }
        }
      }

      // Output remaining frame data directly from input
      if (frameRemaining > 0 && bytesRemainingInCurrentChunk > 0) {
        int bytesToRead = Math.min(frameRemaining, bytesRemainingInCurrentChunk);
        int bytesRead = trackOutput.sampleData(input, bytesToRead, false);
        if (bytesRead == 0) {
          Log.w(TAG, "No progress in input read, breaking to avoid infinite loop");
          break;
        }
        frameRemaining -= bytesRead;
        bytesRemainingInCurrentChunk -= bytesRead;
        // Sanity check
        if (frameRemaining < 0) {
          Log.w(TAG, "frameRemaining became negative after reading: " + frameRemaining + ", resetting to 0");
          frameRemaining = 0;
        }
      }

      if (frameRemaining == 0) {
        // Complete frame
        if (mpegAudioHeader.frameSize >= 24 && mpegAudioHeader.frameSize <= 3000) {
          // Set anchor on first frame after seek/start
          if (anchorTimeUs == C.TIME_UNSET) {
            anchorTimeUs = getChunkTimestampUs(currentChunkIndex);
            anchorSamples = totalSamplesOutput;
            Log.d(TAG, "AUDIO ANCHOR: chunkIndex=" + currentChunkIndex
                + ", anchorTimeUs=" + anchorTimeUs
                + ", initialFrames=" + streamHeaderChunk.initialFrames);
          }

          // Container timestamp for this chunk (same as video)
          long containerTimeUs = getChunkTimestampUs(currentChunkIndex);
          // Sample offset within this chunk for sample-accurate timing
          long samplesSinceChunkStart = totalSamplesOutput - samplesAtChunkStart;
          long sampleOffsetUs = samplesSinceChunkStart * C.MICROS_PER_SECOND / mpegAudioHeader.sampleRate;

          mpegAudioTimeUs = containerTimeUs + sampleOffsetUs;

          trackOutput.sampleMetadata(
              mpegAudioTimeUs,
              C.BUFFER_FLAG_KEY_FRAME,
              mpegAudioHeader.frameSize,
              0,
              null);

          // Accumulate samples
          totalSamplesOutput += mpegAudioHeader.samplesPerFrame;

          // Log periodically
          if (totalSamplesOutput % 115200 == 0) {
            Log.d(TAG, "AUDIO: samples=" + totalSamplesOutput
                + " containerTimeUs=" + containerTimeUs
                + " sampleOffsetUs=" + sampleOffsetUs
                + " timeUs=" + mpegAudioTimeUs
                + " chunk=" + currentChunkIndex + "/" + chunkCount);
          }
        } else {
          Log.e(TAG, "Invalid frame size: " + mpegAudioHeader.frameSize);
        }
      }
    }

    // Compact scratch buffer: move remaining data to front
    int remaining = scratch.bytesLeft();
    if (remaining > 0) {
      byte[] data = scratch.getData();
      int position = scratch.getPosition();
      if (position > 0) {
        System.arraycopy(data, position, data, 0, remaining);
        scratch.setPosition(0);
        scratch.setLimit(remaining);
      }
    } else {
      scratch.reset(0);
    }

    if (bytesRemainingInCurrentChunk == 0) {
      advanceCurrentChunk();
      return true;
    }
    return false;
  }

  public void seekToPosition(long position) {
    if (indexSize == 0) {
      currentChunkIndex = 0;
    } else {
      int index =
          Util.binarySearchFloor(
              keyFrameOffsets, position, /* inclusive= */ true, /* stayInBounds= */ true);
      currentChunkIndex = keyFrameIndices[index];
    }
    // Reset MPEG audio timestamp tracking on seek
    if (isMpegAudio) {
      mpegAudioTimeUs = C.TIME_UNSET;
      frameRemaining = 0;
      scratch.reset(0);
      // Reset anchor - will be re-established from first decoded frame after seek
      anchorTimeUs = C.TIME_UNSET;
      anchorSamples = 0;
      totalSamplesOutput = 0;
      samplesAtChunkStart = 0;
      Log.d(TAG, "Seek to chunk " + currentChunkIndex + ", audio timeline reset");
    }
  }

  public SeekMap.SeekPoints getSeekPoints(long timeUs) {
    if (indexSize == 0) {
      // Return the offset of the first chunk as there are no keyframes in the index.
      return new SeekMap.SeekPoints(
          new SeekPoint(/* timeUs= */ 0, /* position= */ firstIndexChunkOffset));
    }
    // Calculate offset of first chunk in this stream (accounts for initialFrames)
    long firstChunkTimeUs = getChunkTimestampUs(0);
    long frameDurationUs = getFrameDurationUs();
    int targetFrameIndex;
    if (timeUs < firstChunkTimeUs) {
      // Requested time is before this stream starts, target first chunk
      targetFrameIndex = 0;
    } else {
      targetFrameIndex = (int) ((timeUs - firstChunkTimeUs) / frameDurationUs);
      // Adjust for initialFrames: frames before initialFrames appear at negative times
      // Time 0 corresponds to frame initialFrames, not frame 0
      if (streamHeaderChunk.initialFrames > 0) {
        targetFrameIndex += streamHeaderChunk.initialFrames;
      }
      // Clamp to valid chunk indices
      if (targetFrameIndex >= chunkCount) {
        targetFrameIndex = chunkCount - 1;
      }
    }
    int keyFrameIndex =
        Util.binarySearchFloor(
            keyFrameIndices, targetFrameIndex, /* inclusive= */ true, /* stayInBounds= */ true);
    if (keyFrameIndices[keyFrameIndex] == targetFrameIndex) {
      return new SeekMap.SeekPoints(getSeekPoint(keyFrameIndex));
    }
    // The target frame is not a key frame, we look for the two closest ones.
    SeekPoint precedingKeyFrameSeekPoint = getSeekPoint(keyFrameIndex);
    if (keyFrameIndex + 1 < keyFrameOffsets.length) {
      return new SeekMap.SeekPoints(precedingKeyFrameSeekPoint, getSeekPoint(keyFrameIndex + 1));
    } else {
      return new SeekMap.SeekPoints(precedingKeyFrameSeekPoint);
    }
  }

  private long getChunkTimestampUs(int chunkIndex) {
    // AVI dwInitialFrames indicates frames appearing before the initial frame of the AVI file
    // If initialFrames = N, then frames 0..N-1 appear at negative times (before AVI start)
    // Frame N appears at time 0, frame (chunkCount-1) appears at time durationUs
    if (streamHeaderChunk.initialFrames == 0) {
      // Simple case: all frames in positive timeline
      return Util.scaleLargeTimestamp(chunkIndex, durationUs, chunkCount);
    }

    // Calculate frames in positive timeline
    long framesInPositiveTimeline = chunkCount - streamHeaderChunk.initialFrames;
    if (framesInPositiveTimeline <= 0) {
      // All frames appear before time 0 (shouldn't happen in valid AVI)
      return 0;
    }

    // Frame position relative to initialFrames (can be negative for frames before timeline start)
    long positionRelativeToInitialFrames = chunkIndex - streamHeaderChunk.initialFrames;
    // Calculate timestamp: durationUs * position / framesInPositiveTimeline (clamp to non-negative)
    long timestamp = Util.scaleLargeTimestamp(
        positionRelativeToInitialFrames, durationUs, framesInPositiveTimeline);
    // Clamp to non-negative as MediaExtractor doesn't support negative timestamps
    return Math.max(0, timestamp);
  }

  private SeekPoint getSeekPoint(int keyFrameIndex) {
    return new SeekPoint(
        getChunkTimestampUs(keyFrameIndices[keyFrameIndex]), keyFrameOffsets[keyFrameIndex]);
  }

  private static int getChunkIdFourCc(int streamId, @ChunkType int chunkType) {
    int tens = streamId / 10;
    int ones = streamId % 10;
    return (('0' + ones) << 8) | ('0' + tens) | chunkType;
  }
}
