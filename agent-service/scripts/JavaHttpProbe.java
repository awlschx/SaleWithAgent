import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;

// Matches the actual Java transport (JDK HTTP/1.1, pooled client). An empty
// payload is rejected at FastAPI validation, so it invokes no business/model.
class JavaHttpProbe {
    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : "http://127.0.0.1:8000";
        int samples = args.length > 1 ? Integer.parseInt(args[1]) : 300;
        if (samples < 1) throw new IllegalArgumentException("samples must be positive");
        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        var request = HttpRequest.newBuilder(URI.create(base + "/agent/chat/stream"))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        double[] times = new double[samples];
        for (int i = -20; i < samples; i++) {
            long start = System.nanoTime();
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 422) throw new IllegalStateException("Expected validation rejection 422, got " + response.statusCode());
            if (i >= 0) times[i] = (System.nanoTime() - start) / 1e6;
        }
        Arrays.sort(times);
        System.out.printf(java.util.Locale.ROOT,
                "{\"n\":%d,\"p50_ms\":%.3f,\"p95_ms\":%.3f,\"p99_ms\":%.3f,\"expected_status\":422}%n",
                samples, q(times,.5), q(times,.95), q(times,.99));
    }
    static double q(double[] sorted, double p) { return sorted[(int)Math.ceil(sorted.length*p)-1]; }
}
