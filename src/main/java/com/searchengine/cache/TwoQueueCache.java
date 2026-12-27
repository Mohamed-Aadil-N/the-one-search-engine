package com.searchengine.cache;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public class TwoQueueCache<V> {
    private final int maxProbation;
    private final int maxProtected;
    private final int maxGhost;
    private final long maxBytes;
    private final ToBytesFunction<V> byteSizer;

    private final LinkedHashMap<Integer, CacheEntry<V>> probationA1in = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, CacheEntry<V>> protectedAm = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashSet<Integer> ghostA1out = new LinkedHashSet<>();
    private final Set<Integer> evictedIds = new HashSet<>();

    private long currentBytes = 0L;

    @FunctionalInterface
    public interface ToBytesFunction<T> {
        long applyAsLong(T value);
    }

    @FunctionalInterface
    public interface EvictionListener {
        void onEvict(int docId);
    }

    private EvictionListener evictionListener;

    public void setEvictionListener(EvictionListener evictionListener) {
        this.evictionListener = evictionListener;
    }

    private record CacheEntry<T>(T value, long bytes) {}

    public TwoQueueCache(int maxProbation, int maxProtected, int maxGhost, long maxBytes, ToBytesFunction<V> byteSizer) {
        this.maxProbation = Math.max(1, maxProbation);
        this.maxProtected = Math.max(1, maxProtected);
        this.maxGhost = Math.max(1, maxGhost);
        this.maxBytes = Math.max(1024L, maxBytes);
        this.byteSizer = byteSizer;
    }

    public synchronized V get(int docId) {
        CacheEntry<V> prot = protectedAm.get(docId);
        if (prot != null) {
            return prot.value;
        }

        CacheEntry<V> prob = probationA1in.remove(docId);
        if (prob != null) {
            currentBytes -= prob.bytes;
            putProtected(docId, prob.value, prob.bytes);
            return prob.value;
        }
        return null;
    }

    public synchronized void put(int docId, V value) {
        long bytes = Math.max(64L, byteSizer.applyAsLong(value));

        if (protectedAm.containsKey(docId)) {
            CacheEntry<V> prev = protectedAm.remove(docId);
            if (prev != null) currentBytes -= prev.bytes;
            putProtected(docId, value, bytes);
            evictToBudget((long) (maxBytes * 0.85));
            return;
        }

        if (probationA1in.containsKey(docId)) {
            CacheEntry<V> prev = probationA1in.remove(docId);
            if (prev != null) currentBytes -= prev.bytes;
            putProtected(docId, value, bytes);
            evictToBudget((long) (maxBytes * 0.85));
            return;
        }

        if (ghostA1out.remove(docId)) {
            evictedIds.remove(docId);
            putProtected(docId, value, bytes);
            evictToBudget((long) (maxBytes * 0.85));
            return;
        }

        putProbation(docId, value, bytes);
        evictToBudget((long) (maxBytes * 0.85));
    }

    private void putProbation(int docId, V value, long bytes) {
        while (probationA1in.size() >= maxProbation && !probationA1in.isEmpty()) {
            var it = probationA1in.entrySet().iterator();
            Map.Entry<Integer, CacheEntry<V>> eldest = it.next();
            it.remove();
            currentBytes -= eldest.getValue().bytes;
            recordGhost(eldest.getKey());
            notifyEvicted(eldest.getKey());
        }
        probationA1in.put(docId, new CacheEntry<>(value, bytes));
        currentBytes += bytes;
    }

    private void putProtected(int docId, V value, long bytes) {
        while (protectedAm.size() >= maxProtected && !protectedAm.isEmpty()) {
            var it = protectedAm.entrySet().iterator();
            Map.Entry<Integer, CacheEntry<V>> eldest = it.next();
            it.remove();
            currentBytes -= eldest.getValue().bytes;
            recordGhost(eldest.getKey());
            notifyEvicted(eldest.getKey());
        }
        protectedAm.put(docId, new CacheEntry<>(value, bytes));
        currentBytes += bytes;
    }

    private void notifyEvicted(int docId) {
        EvictionListener listener = this.evictionListener;
        if (listener != null) {
            listener.onEvict(docId);
        }
    }

    private void recordGhost(int docId) {
        while (ghostA1out.size() >= maxGhost && !ghostA1out.isEmpty()) {
            Iterator<Integer> it = ghostA1out.iterator();
            int oldest = it.next();
            it.remove();
            evictedIds.add(oldest);
        }
        ghostA1out.add(docId);
    }

    private void evictToBudget(long targetBytes) {
        while (currentBytes > targetBytes) {
            if (!probationA1in.isEmpty()) {
                var it = probationA1in.entrySet().iterator();
                Map.Entry<Integer, CacheEntry<V>> eldest = it.next();
                it.remove();
                currentBytes -= eldest.getValue().bytes;
                recordGhost(eldest.getKey());
                notifyEvicted(eldest.getKey());
            } else if (!protectedAm.isEmpty()) {
                var it = protectedAm.entrySet().iterator();
                Map.Entry<Integer, CacheEntry<V>> eldest = it.next();
                it.remove();
                currentBytes -= eldest.getValue().bytes;
                recordGhost(eldest.getKey());
                notifyEvicted(eldest.getKey());
            } else {
                break;
            }
        }
    }

    public synchronized boolean wasRecentlyEvicted(int docId) {
        return ghostA1out.contains(docId) || evictedIds.contains(docId);
    }

    public synchronized long getCurrentBytes() {
        return currentBytes;
    }
}
