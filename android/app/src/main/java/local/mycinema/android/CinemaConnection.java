package local.mycinema.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

record CinemaConnection(String address, String code) {
    // Finishing a playback save before the next library or resume read keeps handoffs ordered.
    static final ExecutorService REQUESTS = Executors.newSingleThreadExecutor();

    record LibraryResponse(List<LibraryVideo> videos, boolean progressSync) { }
    record Progress(long revision, boolean hasProgress, long positionMs, long durationMs,
                    boolean isCompleted, long resumePositionMs) {
        static Progress read(JSONObject response) throws JSONException {
            return new Progress(response.getLong("revision"), response.getBoolean("hasProgress"),
                    response.getLong("positionMs"), response.getLong("durationMs"),
                    response.getBoolean("isCompleted"), response.getLong("resumePositionMs"));
        }
    }
    record ProgressUpdate(boolean accepted, Progress progress) { }

    static CinemaConnection fromInput(String address, String code) {
        String input = address.trim();
        if (!input.contains("://")) input = "http://" + input;
        URI uri;
        try {
            uri = URI.create(input);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Enter the PC address shown in MyCinema on Windows.");
        }
        String host = uri.getHost();
        int port = uri.getPort() == -1 ? 8765 : uri.getPort();
        if (!"http".equalsIgnoreCase(uri.getScheme()) || !isPrivateAddress(host)
                || port < 1 || port > 65535 || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("Enter the local PC address shown in MyCinema on Windows.");
        }
        String normalized = code.replace(" ", "").trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("[0-9A-HJKMNP-TV-Z]{16}")) {
            throw new IllegalArgumentException("Enter the 16-character access code shown on your PC.");
        }
        return new CinemaConnection("http://" + host + ":" + port, normalized);
    }

    private static boolean isPrivateAddress(String host) {
        if (host == null || !host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) return false;
        String[] octets = host.split("\\.");
        for (String octet : octets) if (Integer.parseInt(octet) > 255) return false;
        int first = Integer.parseInt(octets[0]);
        int second = Integer.parseInt(octets[1]);
        return first == 10 || (first == 172 && second >= 16 && second <= 31) || (first == 192 && second == 168);
    }

    String videoUrl(long id) { return endpoint("video/" + id); }

    private String endpoint(String path) { return address + "/v1/" + code + "/" + path; }

    private HttpURLConnection open(String path) throws IOException {
        HttpURLConnection request = (HttpURLConnection) URI.create(endpoint(path)).toURL().openConnection(Proxy.NO_PROXY);
        request.setConnectTimeout(5000);
        request.setReadTimeout(7000);
        request.setInstanceFollowRedirects(false);
        request.setUseCaches(false);
        return request;
    }

    LibraryResponse loadLibrary() throws IOException, JSONException {
        HttpURLConnection request = open("library");
        try {
            int status = request.getResponseCode();
            if (status == 401) throw new ConnectionError("The access code changed. Copy the current code from your PC.");
            if (status == 403) throw new ConnectionError("Connect your phone to the same home network as your PC.");
            if (status != 200) throw new ConnectionError("The PC did not return a library. Check that MyCinema streaming is on.");
            JSONObject response = readJson(request.getInputStream(), 16 * 1024 * 1024);
            if (response.getInt("version") != 1) throw new ConnectionError("Update MyCinema on both devices and try again.");
            JSONArray videos = response.getJSONArray("videos");
            List<LibraryVideo> library = new ArrayList<>(videos.length());
            for (int i = 0; i < videos.length(); i++) library.add(LibraryVideo.fromJson(videos.getJSONObject(i)));
            return new LibraryResponse(library, response.optBoolean("progressSync"));
        } finally {
            request.disconnect();
        }
    }

    Progress loadProgress(long id) throws IOException, JSONException {
        HttpURLConnection request = openProgress(id);
        try {
            if (request.getResponseCode() != 200) throw new ConnectionError("Could not read progress from the PC.");
            return Progress.read(readJson(request.getInputStream(), 4096));
        } finally {
            request.disconnect();
        }
    }

    ProgressUpdate saveProgress(long id, long revision, long position, long duration, boolean completed)
            throws IOException, JSONException {
        HttpURLConnection request = openProgress(id);
        try {
            byte[] payload = new JSONObject().put("revision", revision).put("positionMs", position)
                    .put("durationMs", duration).put("isCompleted", completed).toString().getBytes(StandardCharsets.UTF_8);
            request.setRequestMethod("PUT");
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "application/json");
            request.setFixedLengthStreamingMode(payload.length);
            try (OutputStream stream = request.getOutputStream()) { stream.write(payload); }
            int status = request.getResponseCode();
            if (status == 200) return new ProgressUpdate(true, Progress.read(readJson(request.getInputStream(), 4096)));
            if (status == 409) return new ProgressUpdate(false, Progress.read(readJson(request.getErrorStream(), 4096)));
            throw new ConnectionError("Could not save progress to the PC.");
        } finally {
            request.disconnect();
        }
    }

    private HttpURLConnection openProgress(long id) throws IOException {
        HttpURLConnection request = open("progress/" + id);
        request.setConnectTimeout(2000);
        request.setReadTimeout(3000);
        return request;
    }

    private JSONObject readJson(InputStream input, int limit) throws IOException, JSONException {
        if (input == null) throw new ConnectionError("MyCinema returned an empty response.");
        try (InputStream stream = input) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (bytes.size() + count > limit) throw new ConnectionError("MyCinema returned too much data.");
                bytes.write(buffer, 0, count);
            }
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    Bitmap loadPoster(long id) throws IOException {
        HttpURLConnection request = open("poster/" + id);
        try {
            if (request.getResponseCode() != 200) return null;
            try (InputStream stream = request.getInputStream()) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = 2;
                return BitmapFactory.decodeStream(stream, null, options);
            }
        } finally {
            request.disconnect();
        }
    }

    static final class ConnectionError extends IOException {
        ConnectionError(String message) { super(message); }
    }
}
