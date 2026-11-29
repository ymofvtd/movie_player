package local.mycinema.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

record CinemaConnection(String address, String code) {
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

    List<LibraryVideo> loadLibrary() throws Exception {
        HttpURLConnection request = open("library");
        try {
            int status = request.getResponseCode();
            if (status == 401) throw new ConnectionError("The access code changed. Copy the current code from your PC.");
            if (status == 403) throw new ConnectionError("Connect your phone to the same home network as your PC.");
            if (status != 200) throw new ConnectionError("The PC did not return a library. Check that MyCinema streaming is on.");
            try (InputStream stream = request.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (bytes.size() + count > 16 * 1024 * 1024) throw new ConnectionError("This library is too large to load on your phone.");
                    bytes.write(buffer, 0, count);
                }
                JSONObject response = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                if (response.getInt("version") != 1) throw new ConnectionError("Update MyCinema on both devices and try again.");
                JSONArray videos = response.getJSONArray("videos");
                List<LibraryVideo> library = new ArrayList<>(videos.length());
                for (int i = 0; i < videos.length(); i++) library.add(LibraryVideo.fromJson(videos.getJSONObject(i)));
                return library;
            }
        } finally {
            request.disconnect();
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
