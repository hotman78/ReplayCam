package jp.replaycam.app;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * Encoded access units on a shared monotonic clock, in microseconds. Video must
 * be encoded without B-frames. The live byte budget covers compressed payload.
 * An export pins selected pages, so neither snapshot nor export copies payload.
 * All bookkeeping and page ownership changes run under this object's lock.
 */
final class ReplayBuffer {
    interface Allocator {
        /** Returns a new writable buffer of exactly the requested capacity. */
        ByteBuffer allocate(int bytes);
        /** Releases the original buffer exactly once. Must not throw. */
        void release(ByteBuffer page);
    }

    private static final int PAGE_BYTES = 1 << 20;
    private static final Allocator HEAP = new Allocator() {
        @Override public ByteBuffer allocate(int bytes) { return ByteBuffer.allocate(bytes); }
        @Override public void release(ByteBuffer page) { }
    };

    private static final class Page {
        // The original buffer's position never changes. Only the producer
        // advances writer; readers create independent views of published bytes.
        ByteBuffer memory;
        ByteBuffer writer;
        long refs;

        Page(ByteBuffer memory) {
            ((Buffer) memory).clear();
            this.memory = memory;
            writer = memory.duplicate();
        }
    }

    static final class Sample {
        final long ptsUs;
        final boolean keyFrame;
        private final Page page;
        private final int offset;
        private final int length;

        private Sample(Page page, int offset, int length, long ptsUs, boolean keyFrame) {
            this.page = page;
            this.offset = offset;
            this.length = length;
            this.ptsUs = ptsUs;
            this.keyFrame = keyFrame;
        }

        int size() { return length; }

        /** Borrowed read-only by contract. Finish all reads before closing the clip. */
        ByteBuffer data() {
            ByteBuffer memory = page.memory;
            if (memory == null) throw new IllegalStateException("Released replay page");
            ByteBuffer view = memory.duplicate();
            ((Buffer) view).position(offset);
            ((Buffer) view).limit(offset + length);
            return view.slice();
        }
    }

    static final class Clip implements AutoCloseable {
        final List<Sample> video;
        final List<Sample> audio;
        final long startUs;
        final long endUs;
        final long bytes;
        private final ReplayBuffer owner;
        private boolean closed;

        private Clip(ReplayBuffer owner, List<Sample> video, List<Sample> audio, long bytes) {
            this.owner = owner;
            this.video = Collections.unmodifiableList(video);
            this.audio = Collections.unmodifiableList(audio);
            this.startUs = video.get(0).ptsUs;
            this.endUs = video.get(video.size() - 1).ptsUs;
            this.bytes = bytes;
            for (int i = 0; i < video.size(); i++) video.get(i).page.refs++;
            for (int i = 0; i < audio.size(); i++) audio.get(i).page.refs++;
        }

        @Override public void close() {
            synchronized (owner) {
                if (closed) return;
                closed = true;
                for (int i = 0; i < video.size(); i++) owner.unpin(video.get(i).page);
                for (int i = 0; i < audio.size(); i++) owner.unpin(audio.get(i).page);
            }
        }
    }

    private final Allocator allocator;
    private final long maxBytes;
    private final int pageSize;
    private final long mappedLimit;
    private long mappedBytes;
    private Page videoTail;
    private Page audioTail;
    private long capacityUs;
    private final Deque<Sample> video = new ArrayDeque<>();
    private final Deque<Sample> audio = new ArrayDeque<>();
    // All retained sync frames except the video head. The next GOP boundary
    // can thus be checked without scanning the entire window per frame.
    private final Deque<Sample> nextKeys = new ArrayDeque<>();
    private long byteCount;

    ReplayBuffer(int capacitySeconds, long maxBytes) {
        this(capacitySeconds, maxBytes, HEAP);
    }

    ReplayBuffer(int capacitySeconds, long maxBytes, Allocator allocator) {
        if (capacitySeconds < 1 || maxBytes < 1 || allocator == null) {
            throw new IllegalArgumentException();
        }
        this.capacityUs = capacitySeconds * 1_000_000L;
        this.maxBytes = maxBytes;
        this.allocator = allocator;
        pageSize = (int) Math.min(maxBytes, PAGE_BYTES);
        // Space for live data plus one full export, packing slack and partial
        // pages at both ends of both tracks. Further overlapping exports share
        // their pages but cannot cause unbounded allocation if a writer stalls.
        mappedLimit = maxBytes > Long.MAX_VALUE / 4 ? Long.MAX_VALUE
                : 2 * maxBytes + maxBytes / 2 + 8L * pageSize;
    }

    private Page newPage(int bytes) {
        if (mappedBytes > mappedLimit - bytes) {
            throw new IllegalStateException("Replay page budget exhausted");
        }
        ByteBuffer memory = null;
        try {
            memory = allocator.allocate(bytes);
            if (memory == null || memory.isReadOnly() || memory.capacity() != bytes) {
                throw new IllegalStateException("Invalid replay page");
            }
            Page page = new Page(memory);
            mappedBytes += bytes;
            return page;
        } catch (RuntimeException | OutOfMemoryError failure) {
            if (memory != null) allocator.release(memory);
            throw new IllegalStateException("Cannot allocate replay page", failure);
        }
    }

    private Sample store(byte[] data, long ptsUs, boolean keyFrame, boolean isVideo) {
        // Separate tails keep delayed audio from pinning obsolete video pages.
        // Large packets that would strand a partially filled page get their own.
        Page page = isVideo ? videoTail : audioTail;
        if (page == null || page.writer.remaining() < data.length) {
            if (data.length > pageSize / 8) {
                page = newPage(data.length);
            } else {
                page = newPage(pageSize);
                if (isVideo) videoTail = page;
                else audioTail = page;
            }
        }
        Sample sample = new Sample(page, page.writer.position(), data.length, ptsUs, keyFrame);
        page.writer.put(data);
        page.refs++;
        byteCount += data.length;
        return sample;
    }

    private void unpin(Page page) {
        if (--page.refs != 0) return;
        if (page == videoTail) videoTail = null;
        if (page == audioTail) audioTail = null;
        ByteBuffer memory = page.memory;
        page.writer = null;
        page.memory = null;
        mappedBytes -= memory.capacity();
        allocator.release(memory);
    }

    private void removeHead(Deque<Sample> track) {
        Sample sample = track.removeFirst();
        byteCount -= sample.length;
        unpin(sample.page);
    }

    synchronized void addVideo(byte[] data, long ptsUs, boolean keyFrame) {
        if (data.length == 0 || ptsUs < 0) return;
        if (!video.isEmpty() && ptsUs <= video.getLast().ptsUs) return;
        if (video.isEmpty() && !keyFrame) return;
        if (data.length > maxBytes) {
            clear();
            return;
        }
        Sample sample = store(data, ptsUs, keyFrame, true);
        if (keyFrame && !video.isEmpty()) nextKeys.addLast(sample);
        video.addLast(sample);
        trimWindow();
        enforceBudget();
    }

    synchronized void setCapacitySeconds(int seconds) {
        if (seconds < 1) throw new IllegalArgumentException();
        capacityUs = seconds * 1_000_000L;
        trimWindow();
    }

    private void trimWindow() {
        if (video.isEmpty()) {
            if (!audio.isEmpty()) trimAudio(audio.getLast().ptsUs - capacityUs);
            return;
        }
        // Retain the GOP that contains the nominal window start.
        long cutoff = video.getLast().ptsUs - capacityUs;
        while (!nextKeys.isEmpty() && nextKeys.getFirst().ptsUs <= cutoff) {
            dropOldestGop();
        }
        trimAudio(video.getFirst().ptsUs);
    }

    synchronized void addAudio(byte[] data, long ptsUs) {
        if (data.length == 0 || data.length > maxBytes || ptsUs < 0) return;
        if (!audio.isEmpty() && ptsUs <= audio.getLast().ptsUs) return;
        if (!video.isEmpty() && ptsUs < video.getFirst().ptsUs) return;
        // An audio encoder may deliver its first packets ahead of the camera.
        if (video.isEmpty()) trimAudio(ptsUs - capacityUs);
        audio.addLast(store(data, ptsUs, false, false));
        enforceBudget();
    }

    private void dropOldestGop() {
        Sample next = nextKeys.removeFirst();
        while (video.getFirst() != next) removeHead(video);
        trimAudio(next.ptsUs);
    }

    private void trimAudio(long fromUs) {
        while (!audio.isEmpty() && audio.getFirst().ptsUs < fromUs) removeHead(audio);
    }

    private void enforceBudget() {
        while (byteCount > maxBytes && !nextKeys.isEmpty()) dropOldestGop();
        // Preserve video if the only remaining GOP can fit on its own.
        while (byteCount > maxBytes && !audio.isEmpty()) removeHead(audio);
        // An oversized GOP cannot be truncated and then continued safely.
        // Wait for the next sync frame instead of retaining dependent frames.
        if (byteCount > maxBytes) clear();
    }

    /**
     * Inclusive end on the capture clock. Returns null until a decodable frame
     * is available. The clip boundaries are the actual first/last video PTS.
     * The caller must close the clip when the export finishes or is cancelled.
     */
    synchronized Clip snapshot(int seconds, long endUs) {
        if (seconds < 1) throw new IllegalArgumentException();
        if (video.isEmpty() || endUs < video.getFirst().ptsUs) return null;
        long cutoff = Math.min(endUs, video.getLast().ptsUs)
                - Math.min(capacityUs, seconds * 1_000_000L);
        long startUs = video.getFirst().ptsUs;
        for (Sample key : nextKeys) {
            if (key.ptsUs > cutoff) break;
            startUs = key.ptsUs;
        }

        List<Sample> frames = new ArrayList<>();
        List<Sample> sound = new ArrayList<>();
        long size = 0;
        for (Sample v : video) {
            if (v.ptsUs > endUs) break;
            if (v.ptsUs < startUs) continue;
            frames.add(v);
            size += v.length;
        }
        long lastUs = frames.get(frames.size() - 1).ptsUs;
        for (Sample a : audio) {
            if (a.ptsUs > lastUs) break;
            if (a.ptsUs < startUs) continue;
            sound.add(a);
            size += a.length;
        }
        return new Clip(this, frames, sound, size);
    }

    synchronized long durationUs() {
        return video.isEmpty() ? 0 : video.getLast().ptsUs - video.getFirst().ptsUs;
    }

    synchronized long bytes() {
        return byteCount;
    }

    synchronized void clearAudio() {
        audioTail = null;
        while (!audio.isEmpty()) removeHead(audio);
    }

    synchronized void clear() {
        videoTail = null;
        nextKeys.clear();
        while (!video.isEmpty()) removeHead(video);
        clearAudio();
    }
}
