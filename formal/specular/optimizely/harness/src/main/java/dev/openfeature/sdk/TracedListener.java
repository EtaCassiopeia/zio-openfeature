package dev.openfeature.sdk;

import java.lang.reflect.Field;
import java.util.function.Supplier;
import zio.openfeature.optimizely.trace.Recorder;

/**
 * Stands between a provider and the state manager of one registration, and records every event that the provider's pool
 * hands to it. It lives in this package because the SDK's listener is package-private. Part of the trace harness.
 */
public final class TracedListener implements EventProviderListener {

    private final FeatureProviderStateManager stateManager;
    private final String registration;
    private final Recorder recorder;

    private TracedListener(FeatureProviderStateManager stateManager, String registration, Recorder recorder) {
        this.stateManager = stateManager;
        this.registration = registration;
        this.recorder = recorder;
    }

    /** Puts a listener for {@code registration} around the state manager. Returns how to read the manager's state. */
    public static Supplier<ProviderState> put(EventProvider provider, String registration, Recorder recorder) {
        EventProviderListener current = listenerOf(provider);
        FeatureProviderStateManager stateManager = current instanceof TracedListener
            ? ((TracedListener) current).stateManager
            : (FeatureProviderStateManager) current;
        provider.setEventProviderListener(new TracedListener(stateManager, registration, recorder));
        return stateManager::getState;
    }

    @Override
    public void onEmit(ProviderEvent event, ProviderEventDetails details) {
        recorder.deliver(
            nameOf(event), registration, stateManager::getState, () -> stateManager.onEmit(event, details));
    }

    private static String nameOf(ProviderEvent event) {
        switch (event) {
            case PROVIDER_CONFIGURATION_CHANGED:
                return "CHANGED";
            case PROVIDER_STALE:
                return "STALE";
            case PROVIDER_READY:
                return "READY";
            default:
                return event.name();
        }
    }

    private static EventProviderListener listenerOf(EventProvider provider) {
        try {
            Field field = EventProvider.class.getDeclaredField("eventProviderListener");
            field.setAccessible(true);
            return (EventProviderListener) field.get(provider);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
