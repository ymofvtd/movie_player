package local.mycinema.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

record LibraryVideo(long id, String title, String type, String details, String searchText, long posterId,
                    long resumePositionMs, boolean isCompleted, long lastPlayedAtMs, long updatedAtMs, long durationMs, long createdAtMs,
                    Group show, Group franchise, int franchiseOrder, int season, int episode) {
    record Group(long id, String title) {
        static Group fromJson(JSONObject group) throws JSONException {
            return group == null ? null : new Group(group.getLong("id"), group.getString("title"));
        }
    }

    boolean canResume() { return !isCompleted && resumePositionMs > 0; }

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
        Group show = Group.fromJson(video.optJSONObject("show"));
        if (show == null && type.equals("Episode")) {
            // Older PCs provide the parent names as context, ending in the season name.
            int seasonStart = context.lastIndexOf(" · ");
            String showName = seasonStart < 0 ? context : context.substring(0, seasonStart);
            show = new Group(0, showName.trim().isEmpty() ? "Other episodes" : showName);
        }
        return new LibraryVideo(video.getLong("id"), title, type, line,
                (title + " " + line).toLowerCase(Locale.ROOT), video.optLong("posterId"),
                video.optLong("resumePositionMs"), video.optBoolean("isCompleted"),
                video.optLong("lastPlayedAtMs", Long.MIN_VALUE), video.optLong("updatedAtMs", Long.MIN_VALUE),
                video.optLong("durationMs"), video.optLong("createdAtMs", Long.MIN_VALUE),
                show, Group.fromJson(video.optJSONObject("franchise")), video.optInt("franchiseOrder"), season, episode);
    }
}
