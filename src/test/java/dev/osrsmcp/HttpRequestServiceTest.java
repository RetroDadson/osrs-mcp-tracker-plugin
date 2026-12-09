package dev.osrsmcp;

import com.google.gson.Gson;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HttpRequestServiceTest {

    private static final String URL = "https://osrsmcp.retrodadson.com/api/update";

    private final AtomicReference<Request> seenRequest = new AtomicReference<>();
    private final AtomicReference<String> seenBody = new AtomicReference<>();

    /** A fake server answering every request with {@code code} (and {@code retryAfter} when set), or failing outright. */
    private HttpRequestService service(int code, String retryAfter, boolean fail) {
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    seenRequest.set(chain.request());
                    Buffer buffer = new Buffer();
                    chain.request().body().writeTo(buffer);
                    seenBody.set(buffer.readUtf8());
                    if (fail) {
                        throw new IOException("server unreachable");
                    }
                    Response.Builder response = new Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(code)
                            .message("status")
                            .body(ResponseBody.create(MediaType.parse("application/json"), "{}"));
                    if (retryAfter != null) {
                        response.header("Retry-After", retryAfter);
                    }
                    return response.build();
                })
                .build();
        return new HttpRequestService(client, new OsrsMcpConfig() {
        }, new Gson());
    }

    @Test
    public void postSendsAuthAndJsonBody() throws Exception {
        HttpRequestService.HttpResponse response = service(200, null, false)
                .post(URL, "my-token", Collections.singletonMap("name", "Zezima")).get(5, TimeUnit.SECONDS);

        assertTrue(response.isSuccessful());
        assertEquals("POST", seenRequest.get().method());
        assertEquals("my-token", seenRequest.get().header("Authorization"));
        assertEquals("{\"name\":\"Zezima\"}", seenBody.get());
    }

    @Test
    public void postReportsTheServersRetryAfterOnRateLimit() throws Exception {
        HttpRequestService.HttpResponse response = service(429, "3", false).post(URL, "my-token", new HashMap<>()).get(5, TimeUnit.SECONDS);

        assertFalse(response.isSuccessful());
        assertEquals(429, response.getCode());
        assertEquals(3, response.getRetryAfterSeconds());
    }

    @Test
    public void postReportsNetworkFailuresAsUnsuccessful() throws Exception {
        HttpRequestService.HttpResponse response = service(200, null, true).post(URL, "my-token", new HashMap<>()).get(5, TimeUnit.SECONDS);

        assertFalse(response.isSuccessful());
        assertEquals(-1, response.getCode());
    }

    @Test
    public void postReturnsBeforeTheServerResponds() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        OkHttpClient slow = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(ResponseBody.create(MediaType.parse("application/json"), "{}"))
                            .build();
                })
                .build();
        HttpRequestService service = new HttpRequestService(slow, new OsrsMcpConfig() {
        }, new Gson());

        long start = System.nanoTime();
        CompletableFuture<HttpRequestService.HttpResponse> pending = service.post(URL, "my-token", new HashMap<>());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue("post blocked for " + elapsedMs + "ms", elapsedMs < 1000);
        assertFalse(pending.isDone());

        release.countDown();
        assertTrue(pending.get(5, TimeUnit.SECONDS).isSuccessful());
        slow.dispatcher().executorService().shutdown();
    }

    @Test
    public void retryAfterParsingIgnoresMissingAndNonNumericValues() {
        assertEquals(0, HttpRequestService.parseRetryAfterSeconds(null));
        assertEquals(0, HttpRequestService.parseRetryAfterSeconds("Wed, 21 Oct 2026 07:28:00 GMT"));
        assertEquals(0, HttpRequestService.parseRetryAfterSeconds("-5"));
        assertEquals(12, HttpRequestService.parseRetryAfterSeconds(" 12 "));
    }

    @Test
    public void syncEventsSerializeWithTheirTypeAndTimeButNotTheirOwner() {
        String json = new Gson().toJson(new ClueCompletion("Zezima", "hard", "2026-12-02T12:00:00Z"));
        assertEquals("{\"type\":\"clue_completed\",\"occurred_at\":\"2026-12-02T12:00:00Z\",\"tier\":\"hard\"}", json);
    }
}
