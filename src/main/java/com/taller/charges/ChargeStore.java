package com.taller.charges;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Logger;

@Component
public class ChargeStore {

    private static final Logger log = Logger.getLogger(ChargeStore.class.getName());

    private final ConcurrentMap<String, Charge> byKey = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Charge> byId = new ConcurrentHashMap<>();
    private final List<Charge> all = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Object> keyLocks = new ConcurrentHashMap<>();

    public Object keyLock(String key) {
        return keyLocks.computeIfAbsent(key, k -> new Object());
    }

    public Charge findByKey(String key) {
        return byKey.get(key);
    }

    public void save(String key, Charge charge) {
        Charge existing = byKey.putIfAbsent(key, charge);
        if (existing != null) {
            return;
        }
        byId.put(charge.id(), charge);
        all.add(charge);
    }

    public Charge findById(String id) {
        return byId.get(id);
    }

    public List<Charge> findByEmail(String email) {
        log.info("running: SELECT * FROM charges WHERE customer_email = ?");

        if (email == null) {
            return List.of();
        }

        List<Charge> results = new ArrayList<>();
        synchronized (all) {
            for (Charge c : all) {
                if (email.equals(c.customerEmail())) {
                    results.add(c);
                }
            }
        }
        return results;
    }
}
