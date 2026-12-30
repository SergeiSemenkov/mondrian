/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2004-2005 TONBELLER AG
// Copyright (C) 2006-2017 Hitachi Vantara and others
// All Rights Reserved.
*/
package mondrian.rolap;

import mondrian.calc.TupleList;
import mondrian.olap.Exp;
import mondrian.olap.FunDef;
import mondrian.olap.NativeEvaluator;
import mondrian.rolap.cache.SmartCache;
import mondrian.rolap.cache.SoftSmartCache;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Composite of {@link RolapNative}s. Uses chain of responsibility
 * to select the appropriate {@link RolapNative} evaluator.
 */
public class RolapNativeRegistry extends RolapNative {

    private Map<String, RolapNative> nativeEvaluatorMap =
        new HashMap<String, RolapNative>();

    private final ReadWriteLock readWriteLock = new ReentrantReadWriteLock();
    private final Lock readLock = readWriteLock.readLock();
    private final Lock writeLock = readWriteLock.writeLock();

    /** Combinations of one dimension's attributes, by cube and levels ({@link AttributeAutoExist}). */
    private final SmartCache<List<String>, TupleList> combinations =
        new SoftSmartCache<List<String>, TupleList>();

    public RolapNativeRegistry() {
        super.setEnabled(true);
        // Mondrian functions which might be evaluated natively.
        register("NonEmptyCrossJoin".toUpperCase(), new RolapNativeCrossJoin());
        register("CrossJoin".toUpperCase(), new RolapNativeCrossJoin());
        register("TopCount".toUpperCase(), new RolapNativeTopCount());
        register("Filter".toUpperCase(), new RolapNativeFilter());
    }

    /**
     * Returns the matching NativeEvaluator or null if <code>fun</code> can not
     * be executed in SQL for the given context and arguments.
     */
    public NativeEvaluator createEvaluator(
        RolapEvaluator evaluator, FunDef fun, Exp[] args)
    {
        if (!isEnabled()) {
            return null;
        }

        RolapNative rn = null;
        readLock.lock();
        try {
            rn = nativeEvaluatorMap.get(fun.getName().toUpperCase());
        } finally {
            readLock.unlock();
        }

        if (rn == null) {
            return null;
        }

        if (args.length > 0 && evaluator.isSetMovedOutOfSubcube(args[0])) {
            return null;
        }

        NativeEvaluator ne = rn.createEvaluator(evaluator, fun, args);

        if (ne != null) {
            if (listener != null) {
                NativeEvent e = new NativeEvent(this, ne);
                listener.foundEvaluator(e);
            }
        }
        return ne;
    }

    public void register(String funName, RolapNative rn) {
        writeLock.lock();
        try {
            nativeEvaluatorMap.put(funName, rn);
        } finally {
            writeLock.unlock();
        }
    }

    /** for testing */
    void setListener(Listener listener) {
        super.setListener(listener);
        readLock.lock();
        try {
            for (RolapNative rn : nativeEvaluatorMap.values()) {
                rn.setListener(listener);
            }
        } finally {
            readLock.unlock();
        }
    }

    /** for testing */
    void useHardCache(boolean hard) {
        readLock.lock();
        try {
            for (RolapNative rn : nativeEvaluatorMap.values()) {
                rn.useHardCache(hard);
            }
        } finally {
            readLock.unlock();
        }
    }

    TupleList getCombinations(List<String> key) {
        return combinations.get(key);
    }

    void putCombinations(List<String> key, TupleList tuples) {
        combinations.put(key, tuples);
    }

    void flushAllNativeSetCache() {
        combinations.clear();
        readLock.lock();
        try {
            for (String key : nativeEvaluatorMap.keySet()) {
                RolapNative currentRolapNative = nativeEvaluatorMap.get(key);
                if (currentRolapNative instanceof RolapNativeSet
                        && currentRolapNative != null)
                {
                    RolapNativeSet currentRolapNativeSet =
                            (RolapNativeSet) currentRolapNative;
                    currentRolapNativeSet.flushCache();
                }
            }
        } finally {
            readLock.unlock();
        }
    }
}

// End RolapNativeRegistry.java
