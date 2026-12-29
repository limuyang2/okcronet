package okcronet;

import okcronet.download.FakeRequest;
import okcronet.download.Info;
import okcronet.download.TestEngine;
import okcronet.http.ForwardingRequestBody;
import okcronet.http.MediaType;
import okcronet.http.Request;
import okcronet.http.RequestBody;
import okcronet.http.Response;
import okio.Buffer;
import okio.BufferedSink;
import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class JavaInteropTest {
    private final TestEngine engine = new TestEngine((builder, callback) ->
            new FakeRequest(callback, new byte[0], new Info(), 1));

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
