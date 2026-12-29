package okcronet;

import okcronet.download.FakeRequest;
import okcronet.download.Info;
import okcronet.download.TestEngine;
import okcronet.http.ForwardingRequestBody;
import okcronet.http.MediaType;
import okcronet.http.Request;
import okcronet.http.RequestBody;
import okcronet.http.Response;
import okcronet.logging.HttpLoggingInterceptor;
import okcronet.sse.EventSource;
import okcronet.sse.EventSourceListener;
import okcronet.sse.EventSourceOptions;
import okcronet.sse.EventSources;
import okcronet.sse.SseEvent;
import okcronet.sse.SseReconnectPolicy;
import okio.Buffer;
import okio.BufferedSink;
import org.junit.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class JavaInteropTest {
    private final TestEngine engine = new TestEngine((builder, callback) ->
            new FakeRequest(callback, new byte[0], new Info(), 1));

    @Test
    public void classTagValueAndTypeKeyCancelIndependently() throws IOException {
        CronetClient client = new CronetClient.Builder(engine).build();
        Request request = new Request.Builder().url("https://example.com/").build();
        Call plain = client.newCall(request.newBuilder().tag(String.class).build());
        Call typed = client.newCall(request.newBuilder().tag(String.class, "screen").build());
        try (Response first = plain.execute(); Response second = typed.execute()) {
            client.cancelAll(String.class);
            assertTrue(plain.isCanceled());
            assertFalse(typed.isCanceled());
            client.cancelAllByType(String.class);
            assertTrue(typed.isCanceled());
        }
    }

    @Test
    public void structuredHttpErrorAndLoggingAreAvailableToJava() throws Exception {
        Info limited = new Info(Collections.singletonMap("Retry-After", Collections.singletonList("7")),
                429, "https://example.com/", false, 0L);
        TestEngine transport = new TestEngine((builder, callback) ->
                new FakeRequest(callback, new byte[] { 1, 2, 3 }, limited, 1));
        StringBuilder output = new StringBuilder();
        HttpLoggingInterceptor logging = new HttpLoggingInterceptor(output::append);
        logging.setLevel(HttpLoggingInterceptor.Level.BODY);
        logging.redactHeader("X-Key");
        CronetClient client = new CronetClient.Builder(transport).addInterceptor(logging).build();
        Request request = new Request.Builder().url("https://example.com/?token=private")
                .header("X-Key", "private").errorBodyPreview(2).build();
        assertEquals("https://example.com/", HttpLoggingInterceptor.logUrl(request.getUrl()));
        assertEquals(TimeoutPhase.UNKNOWN, new CronetTimeoutException().getPhase());
        CompletableFuture<HttpStatusException> result = new CompletableFuture<>();
        EventSourceOptions options = new EventSourceOptions.Builder().firstEventTimeoutMillis(500).build();
        EventSources.createFactory(client, options).newEventSource(request, new EventSourceListener() {
            @Override public void onFailure(EventSource source, Throwable error, Response response) {
                result.complete((HttpStatusException) error);
            }
        });
        HttpStatusException error = result.get(3, TimeUnit.SECONDS);
        assertEquals(429, error.getCode());
        assertEquals(Long.valueOf(7000), error.getRetryAfterMillis());
        assertEquals(2, error.getErrorBodyPreview().size());
        assertFalse(output.toString().contains("private"));
    }

    @Test
    public void reconnectingJavaListenerSeesOneTerminalCallback() throws Exception {
        Info stream = new Info(Collections.singletonMap("Content-Type", Collections.singletonList("text/event-stream")),
                200, "https://example.com/", false, 0L);
        AtomicInteger calls = new AtomicInteger();
        TestEngine transport = new TestEngine((builder, callback) -> {
            calls.incrementAndGet();
            return new FakeRequest(callback, "data: test\n\n".getBytes(), stream, 1);
        });
        CronetClient client = new CronetClient.Builder(transport).build();
        EventSourceOptions options = new EventSourceOptions.Builder().sessionTimeoutMillis(3000)
                .reconnectPolicy(new SseReconnectPolicy.Builder().maxRetries(1).initialDelayMillis(0)
                        .maxDelayMillis(1000).multiplier(2.0).jitter(0.0).build()).build();
        Request request = new Request.Builder().url("https://example.com/").build();
        StringBuilder order = new StringBuilder();
        CompletableFuture<String> result = new CompletableFuture<>();
        EventSources.createFactory(client, options).newEventSource(request, new EventSourceListener() {
            @Override public void onOpen(EventSource source, Response response) { order.append("open "); }
            @Override public void onEvent(EventSource source, String id, String type, String data) {
                order.append(data).append(' ');
            }
            @Override public void onReconnecting(EventSource source, SseEvent.Reconnecting event) {
                order.append("retry ").append(event.getAttempt()).append(' ');
            }
            @Override public void onClosed(EventSource source) {
                order.append("closed ").append(source.getMetrics().getReconnectCount())
                        .append('/').append(source.getMetrics().getEventCount());
                result.complete(order.toString());
            }
            @Override public void onFailure(EventSource source, Throwable t, Response response) {
                result.completeExceptionally(t);
            }
        });
        assertEquals("open test retry 1 open test closed 1/2", result.get(4, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
    }

    @Test
    public void eventSourceReportsInvalidContentTypeWithMetadata() throws Exception {
        CronetClient client = new CronetClient.Builder(engine).build();
        Request request = new Request.Builder().url("https://example.com/").build();
        EventSourceOptions options = new EventSourceOptions.Builder()
                .idleTimeoutMillis(1000).maxEventBytes(4096).build();
        CompletableFuture<Integer> status = new CompletableFuture<>();
        EventSource source = EventSources.createFactory(client, options)
                .newEventSource(request, new EventSourceListener() {
                    @Override public void onFailure(EventSource source, Throwable t, Response response) {
                        status.complete(response.getCode());
                    }
                });
        assertEquals("text/event-stream", source.request().header("Accept"));
        assertEquals(200, status.get(2, TimeUnit.SECONDS).intValue());
        source.cancel();
    }

    @Test
    public void legacyBodyAndCheckedForwardingOverrides() throws IOException {
        RequestBody legacy = new RequestBody() {
            @Override public MediaType contentType() { return null; }
            @Override public long length() { return 1; }
            @Override public void writeTo(BufferedSink sink) throws IOException { sink.writeByte(42); }
        };
        ForwardingRequestBody wrapper = new ForwardingRequestBody(legacy) {
            @Override public long length() throws IOException { return delegate().length() + 1; }
            @Override public void writeTo(BufferedSink sink) throws IOException {
                super.writeTo(sink);
                sink.writeByte(43);
            }
        };
        assertFalse(legacy.isOneShot());
        assertSame(legacy, wrapper.delegate());
        assertEquals(2, wrapper.length());
        Buffer buffer = new Buffer();
        wrapper.writeTo(buffer);
        assertEquals("*+", buffer.readUtf8());
    }

    @Test
    public void builtListsAreImmutableSnapshotsAndNullInterceptorsFailAtBuild() {
        CronetClient.Builder builder = new CronetClient.Builder(engine);
        Interceptor interceptor = chain -> chain.proceed(chain.request());
        for (int size = 0; size <= 2; size++) {
            CronetClient client = builder.build();
            builder.addInterceptor(interceptor).addRequestAnnotation(size);
            assertEquals(size, client.getInterceptors().size());
            assertThrows(UnsupportedOperationException.class, () -> client.getInterceptors().add(interceptor));
            if (size == 0) {
                assertNull(client.getAnnotationList());
            } else {
                assertEquals(size, client.getAnnotationList().size());
                assertThrows(UnsupportedOperationException.class, () -> client.getAnnotationList().clear());
            }
        }
        builder.interceptors().add(null);
        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    public void threeMethodChainUsesClientTimeoutsAtNetworkInterceptor() throws IOException {
        CronetClient client = new CronetClient.Builder(engine)
                .setReadTimeoutMillis(123)
                .setTrafficStatsTag(77)
                .build();
        assertEquals(Integer.valueOf(77), client.getTrafficStatsTag());
        assertNull(client.newBuilder().clearTrafficStatsTag().build().getTrafficStatsTag());
        Request request = new Request.Builder().url("https://example.com/").build();
        Call call = client.newCall(request);
        Interceptor.Chain chain = new Interceptor.Chain() {
            @Override public Request request() { return request; }
            @Override public Call call() { return call; }
            @Override public Response proceed(Request request) { throw new AssertionError(); }
        };
        assertThrows(UnsupportedOperationException.class, chain::readTimeoutMillis);
        assertThrows(UnsupportedOperationException.class, chain::writeTimeoutMillis);
        assertThrows(UnsupportedOperationException.class, () -> chain.withReadTimeout(1, TimeUnit.SECONDS));
        assertThrows(UnsupportedOperationException.class, () -> chain.withWriteTimeout(1, TimeUnit.SECONDS));
        try (Response response = new CallCronetInterceptor(client).intercept(chain)) {
            assertEquals(TimeUnit.MILLISECONDS.toNanos(123), response.getBody().source().timeout().timeoutNanos());
        }
    }
}
