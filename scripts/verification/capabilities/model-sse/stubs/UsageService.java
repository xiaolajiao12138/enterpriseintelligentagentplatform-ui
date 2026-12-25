package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 仅观察真实 ModelService 调用的逐次结算，不代替平台计量集成验证。 */
public final class UsageService {
    public final AtomicInteger started = new AtomicInteger();
    public final Map<String, String> outcomes = new ConcurrentHashMap<>();
    public final Map<String, Map<String, Object>> recordedUsage = new ConcurrentHashMap<>();
    public final AtomicInteger settledFailures = new AtomicInteger();
    public volatile Map<String, Object> lastUsage = Map.of();
    public String begin(ExecutionScope scope, String modelId, String capability, long input, long output) {
        String id = Integer.toString(started.incrementAndGet()); outcomes.put(id, "RESERVED"); return id;
    }
    public void success(String id, Map<String, Object> usage) { lastUsage = usage; recordedUsage.put(id, usage); outcomes.put(id, "SUCCEEDED"); }
    public void failed(String id, String error) { recordedUsage.put(id, Map.of()); outcomes.put(id, "FAILED"); }
    public void settle(String id, Map<String, Object> usage, String error) {
        recordedUsage.put(id, usage); outcomes.put(id, "FAILED"); settledFailures.incrementAndGet();
    }
}
