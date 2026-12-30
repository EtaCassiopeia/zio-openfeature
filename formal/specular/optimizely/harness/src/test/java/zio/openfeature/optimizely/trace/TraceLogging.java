package zio.openfeature.optimizely.trace;

import java.util.Set;
import org.slf4j.ILoggerFactory;
import org.slf4j.IMarkerFactory;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.helpers.BasicMarkerFactory;
import org.slf4j.helpers.LegacyAbstractLogger;
import org.slf4j.helpers.MessageFormatter;
import org.slf4j.helpers.NOPLogger;
import org.slf4j.helpers.NOPMDCAdapter;
import org.slf4j.spi.MDCAdapter;
import org.slf4j.spi.SLF4JServiceProvider;

/**
 * The SLF4J provider of the module's test class path, which has none otherwise. Some steps inside the two SDKs can only
 * be seen by what they log; those lines go to the {@link Recorder}, on the thread that logs. Everything else is dropped,
 * as it is without a provider.
 */
public final class TraceLogging implements SLF4JServiceProvider {

    private static final Set<String> HEARD = Set.of(
        "com.optimizely.ab.config.PollingProjectConfigManager",
        "com.optimizely.ab.config.HttpProjectConfigManager",
        "com.optimizely.ab.optimizelyconfig.OptimizelyConfigService",
        "dev.openfeature.sdk.FeatureProviderStateManager");

    private final IMarkerFactory markers = new BasicMarkerFactory();
    private final MDCAdapter mdc = new NOPMDCAdapter();

    @Override
    public ILoggerFactory getLoggerFactory() {
        return TraceLogging::logger;
    }

    private static Logger logger(String name) {
        return HEARD.contains(name) ? new Heard(name) : NOPLogger.NOP_LOGGER;
    }

    @Override
    public IMarkerFactory getMarkerFactory() {
        return markers;
    }

    @Override
    public MDCAdapter getMDCAdapter() {
        return mdc;
    }

    @Override
    public String getRequestedApiVersion() {
        return "2.0.99";
    }

    @Override
    public void initialize() {}

    private static final class Heard extends LegacyAbstractLogger {
        private static final long serialVersionUID = 1L;

        Heard(String name) {
            this.name = name;
        }

        @Override
        protected String getFullyQualifiedCallerName() {
            return null;
        }

        @Override
        protected void handleNormalizedLoggingCall(
            Level level, Marker marker, String message, Object[] arguments, Throwable throwable) {
            Recorder.logged(MessageFormatter.basicArrayFormat(message, arguments));
        }

        @Override
        public boolean isTraceEnabled() {
            return false;
        }

        @Override
        public boolean isDebugEnabled() {
            return true;
        }

        @Override
        public boolean isInfoEnabled() {
            return true;
        }

        @Override
        public boolean isWarnEnabled() {
            return true;
        }

        @Override
        public boolean isErrorEnabled() {
            return true;
        }
    }
}
