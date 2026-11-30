package local.mycinema.android;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class LibraryBrowser {
    enum Category {
        HOME("MyCinema"), DOWNLOADS("Downloads"), CONTINUE("Continue Watching"), RECENT("Recently Added"),
        MOVIES("Movies"), SHOWS("TV Shows"), FRANCHISES("Franchises"), UNCATEGORIZED("Uncategorized"),
        MORE("More"), PC("PC connection");

        final String title;
        Category(String title) { this.title = title; }
    }

    record Page(Category category, LibraryVideo.Group group) {
        Page(Category category) { this(category, null); }
        String title() { return group == null ? category.title : group.title(); }
    }

    interface Row { }
    record Heading(String title) implements Row { }
    record Link(String title, Page page) implements Row { }
    record Video(LibraryVideo video) implements Row { }

    private static final int CONTINUE_PREVIEW_SIZE = 3;
    private static final Comparator<LibraryVideo> BY_TITLE =
            Comparator.comparing(LibraryVideo::title, String.CASE_INSENSITIVE_ORDER).thenComparingLong(LibraryVideo::id);
    private static final Comparator<LibraryVideo> BY_LAST_PLAYED =
            Comparator.comparingLong(LibraryVideo::lastPlayedAtMs).reversed().thenComparing(BY_TITLE);
    private static final Comparator<LibraryVideo> RESUMABLE_FIRST = Comparator.comparingLong((LibraryVideo video) ->
            video.canResume() ? video.lastPlayedAtMs() : Long.MIN_VALUE).reversed().thenComparing(BY_TITLE);
    private static final Comparator<LibraryVideo> BY_ADDED = Comparator.comparingLong(LibraryVideo::createdAtMs)
            .thenComparingLong(LibraryVideo::id).reversed();
    private static final Comparator<LibraryVideo> BY_EPISODE = Comparator.comparingInt((LibraryVideo video) -> seasonOrder(video.season()))
            .thenComparingInt(LibraryVideo::episode).thenComparing(BY_TITLE);

    private LibraryBrowser() { }

    static List<Row> rows(List<LibraryVideo> library, Page page, String search) {
        String query = search.trim().toLowerCase(Locale.ROOT);
        Category category = page.category();
        List<LibraryVideo> matches = new ArrayList<>();
        for (LibraryVideo video : library) {
            if (!includes(category, video) || !video.searchText().contains(query)) continue;
            if (page.group() == null || sameGroup(page.group(), groupFor(category, video))) {
                matches.add(video);
            }
        }

        List<Row> rows = new ArrayList<>();
        if (category == Category.HOME && query.isEmpty()) {
            if (matches.isEmpty()) return rows;
            List<LibraryVideo> continueWatching = new ArrayList<>();
            for (LibraryVideo video : matches) {
                if (video.canResume()) continueWatching.add(video);
            }
            if (!continueWatching.isEmpty()) {
                rows.add(new Heading(Category.CONTINUE.title));
                continueWatching.sort(BY_LAST_PLAYED);
                addVideos(rows, continueWatching.subList(0, Math.min(continueWatching.size(), CONTINUE_PREVIEW_SIZE)));
                if (continueWatching.size() > CONTINUE_PREVIEW_SIZE) {
                    rows.add(new Link("All in-progress videos", new Page(Category.CONTINUE)));
                }
            }
            rows.add(new Heading(Category.RECENT.title));
            matches.sort(BY_ADDED);
            addVideos(rows, matches.subList(0, Math.min(matches.size(), 3)));
            if (matches.size() > 3) rows.add(new Link("All recently added videos", new Page(Category.RECENT)));
        } else if (category == Category.MORE) {
            for (Category section : new Category[] {Category.CONTINUE, Category.RECENT, Category.FRANCHISES,
                    Category.UNCATEGORIZED}) rows.add(new Link(section.title, new Page(section)));
            rows.add(new Link(Category.PC.title, new Page(Category.PC)));
        } else if (page.group() == null && (category == Category.SHOWS || category == Category.FRANCHISES)) {
            matches.stream().map(video -> groupFor(category, video)).distinct()
                    .sorted(Comparator.comparing(LibraryVideo.Group::title, String.CASE_INSENSITIVE_ORDER)
                            .thenComparingLong(LibraryVideo.Group::id))
                    .forEach(group -> rows.add(new Link(group.title(), new Page(category, group))));
        } else {
            matches.sort(switch (category) {
                case HOME -> Comparator.comparing(LibraryVideo::canResume).reversed().thenComparing(RESUMABLE_FIRST);
                case CONTINUE -> BY_LAST_PLAYED;
                case RECENT -> BY_ADDED;
                case SHOWS -> BY_EPISODE;
                case FRANCHISES -> Comparator.comparingInt(LibraryVideo::franchiseOrder).thenComparing(BY_EPISODE);
                default -> BY_TITLE;
            });
            if (category == Category.SHOWS) {
                int season = -1;
                for (LibraryVideo video : matches) {
                    if (video.season() != season) {
                        season = video.season();
                        rows.add(new Heading(seasonTitle(season)));
                    }
                    rows.add(new Video(video));
                }
            } else {
                addVideos(rows, matches);
            }
        }
        return rows;
    }

    private static boolean includes(Category category, LibraryVideo video) {
        return switch (category) {
            case CONTINUE -> video.canResume();
            case MOVIES -> video.type().equals("Movie");
            case SHOWS -> video.show() != null;
            case FRANCHISES -> video.franchise() != null;
            case UNCATEGORIZED -> !video.type().equals("Movie") && video.show() == null;
            default -> true;
        };
    }

    private static LibraryVideo.Group groupFor(Category category, LibraryVideo video) {
        return category == Category.SHOWS ? video.show() : video.franchise();
    }

    static boolean sameGroup(LibraryVideo.Group selected, LibraryVideo.Group candidate) {
        return candidate != null && (selected.id() == 0 ? selected.equals(candidate) : selected.id() == candidate.id());
    }

    static int seasonOrder(int season) { return season == 0 ? Integer.MAX_VALUE : season; }

    static String seasonTitle(int season) { return season == 0 ? "Specials" : "Season " + season; }

    static List<LibraryVideo> episodes(List<LibraryVideo> library, LibraryVideo.Group show) {
        List<LibraryVideo> episodes = new ArrayList<>();
        if (show != null) {
            for (LibraryVideo video : library) {
                if (sameGroup(show, video.show())) episodes.add(video);
            }
            episodes.sort(BY_EPISODE);
        }
        return episodes;
    }

    private static void addVideos(List<Row> rows, List<LibraryVideo> videos) {
        for (LibraryVideo video : videos) rows.add(new Video(video));
    }
}
