package local.mycinema.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

record LibraryVideo(long id, String title, String type, String details, String searchText, long posterId,
                    long resumePositionMs, boolean isCompleted) {
    static LibraryVideo fromJson(JSONObject video) throws JSONException {
        String title = video.getString("title");
        String type = video.getString("type");
        String context = video.getString("context");
        List<String> details = new ArrayList<>();
        if (!context.trim().isEmpty()) details.add(context);
        int season = video.optInt("season");
        int episode = video.optInt("episode");
        int episodeEnd = video.optInt("episodeEnd");
        if (episode > 0) {
            String number = String.format(Locale.ROOT, "S%02d E%02d", season, episode);
            if (episodeEnd > episode) number += String.format(Locale.ROOT, "–%02d", episodeEnd);
            details.add(number);
        }
        int year = video.optInt("year");
        if (year > 0) details.add(Integer.toString(year));
        if (!video.isNull("edition")) details.add(video.getString("edition"));
        String line = String.join(" · ", details);
        return new LibraryVideo(video.getLong("id"), title, type, line,
                (title + " " + line).toLowerCase(Locale.ROOT), video.optLong("posterId"),
                video.optLong("resumePositionMs"), video.optBoolean("isCompleted"));
    }
}
