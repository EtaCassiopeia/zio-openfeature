package com.optimizely.ab;

import java.io.IOException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import zio.openfeature.optimizely.trace.Recorder;

/**
 * A datafile client that records the poller's requests, for providers without a staleness watchdog. With one, the
 * provider wraps the Apache client itself ({@link ObservingOptimizelyHttpClient}), which then records them.
 */
public final class RecordingHttpClient extends OptimizelyHttpClient {

    private final Recorder recorder;

    private RecordingHttpClient(CloseableHttpClient underlying, Recorder recorder) {
        super(underlying);
        this.recorder = recorder;
    }

    public static OptimizelyHttpClient wrapping(OptimizelyHttpClient delegate, Recorder recorder) {
        return new RecordingHttpClient((CloseableHttpClient) delegate.getHttpClient(), recorder);
    }

    @Override
    public CloseableHttpResponse execute(HttpUriRequest request) throws IOException {
        return recorder.fetch(this, request, () -> super.execute(request));
    }

    @Override
    public void close() throws IOException {
        recorder.closeConfigManager(super::close);
    }
}
