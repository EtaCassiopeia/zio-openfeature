package com.optimizely.ab;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;

/** Tells whether an {@link OptimizelyHttpClient} was closed, by its connection pool. Part of the trace harness. */
public final class ClientState {

    private ClientState() {}

    public static boolean isClosed(OptimizelyHttpClient client) {
        Object pool = read(client.getHttpClient(), "connManager");
        return ((AtomicBoolean) read(pool, "isShutDown")).get();
    }

    private static Object read(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(target.getClass().getName() + "." + name, e);
        }
    }
}
