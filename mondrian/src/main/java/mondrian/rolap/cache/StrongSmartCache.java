package mondrian.rolap.cache;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;

/**
 * Cache implementation with strong keys and strong values.
 *
 * Optional LRU bound:
 * - maxEntries <= 0 : unbounded
 * - maxEntries  > 0 : evict eldest entry when size exceeds maxEntries
 *
 * Thread-safety is provided by SmartCacheImpl's read/write lock. {@code get} runs under the read
 * lock, so several threads read at once; an access-ordered LinkedHashMap relinks its entries on
 * every get, which concurrent readers corrupt (lost entries, a cycle that an iteration in
 * {@code execute} never leaves). Engine .129: the map is access-ordered only when it is bounded
 * (the order is what picks the entry to evict), and then its gets are serialized on the map;
 * an unbounded cache keeps insertion order and reads without a second lock.
 */
public class StrongSmartCache<K, V> extends SmartCacheImpl<K, V> {
    private final int maxEntries;
    private final LinkedHashMap<K, V> cache;

    public StrongSmartCache() {
        this(0);
    }

    public StrongSmartCache(final int maxEntries) {
        this.maxEntries = maxEntries;
        this.cache = new LinkedHashMap<K, V>(16, 0.75f, maxEntries > 0) {
            @Override
            protected boolean removeEldestEntry(Entry<K, V> eldest) {
                return StrongSmartCache.this.maxEntries > 0
                        && size() > StrongSmartCache.this.maxEntries;
            }
        };
    }

    @Override
    protected Iterator<Map.Entry<K, V>> iteratorImpl() {
        return cache.entrySet().iterator();
    }

    @Override
    protected V putImpl(K key, V value) {
        return cache.put(key, value);
    }

    @Override
    protected V getImpl(K key) {
        if (maxEntries > 0) {
            synchronized (cache) {
                return cache.get(key);
            }
        }
        return cache.get(key);
    }

    @Override
    protected V removeImpl(K key) {
        return cache.remove(key);
    }

    @Override
    protected void clearImpl() {
        cache.clear();
    }

    @Override
    protected int sizeImpl() {
        return cache.size();
    }
}