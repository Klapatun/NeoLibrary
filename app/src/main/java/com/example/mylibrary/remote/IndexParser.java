package com.example.mylibrary.remote;

import com.example.mylibrary.db.BookDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses the library server's index and file-link JSON. No socket: the caller
 * already has the body. A malformed body throws, and the caller must not touch
 * the catalog. One work object is {@link #parseWork}, the same rule as an
 * element of {@code works}.
 */
public final class IndexParser {

    private IndexParser() {}

    public static List<BookDatabase.RemoteWork> parseIndex(String body) throws JSONException {
        if (body == null) throw new JSONException("empty index");
        JSONObject root = new JSONObject(body);
        if (!root.has("works") || root.isNull("works")) {
            throw new JSONException("works");
        }
        JSONArray works = root.getJSONArray("works");
        ArrayList<BookDatabase.RemoteWork> out = new ArrayList<BookDatabase.RemoteWork>();
        for (int i = 0; i < works.length(); i++) {
            out.add(parseWork(works.getJSONObject(i)));
        }
        return out;
    }

    /**
     * One work object, the same required fields as an element of {@code works}
     * in {@link #parseIndex}. Missing object or a missing required field throws.
     */
    public static BookDatabase.RemoteWork parseWork(String body) throws JSONException {
        if (body == null) throw new JSONException("empty work");
        return parseWork(new JSONObject(body));
    }

    /** The temporary file URL from {@code GET /files/<remote_key>}. Not logged. */
    public static String parseFileUrl(String body) throws JSONException {
        if (body == null) throw new JSONException("empty file link");
        JSONObject root = new JSONObject(body);
        if (!root.has("url") || root.isNull("url")) throw new JSONException("url");
        String url = root.getString("url");
        if (url.length() == 0) throw new JSONException("url");
        return url;
    }

    private static BookDatabase.RemoteWork parseWork(JSONObject work) throws JSONException {
        String remoteId = text(work, "remote_id");
        if (remoteId == null || remoteId.length() == 0) {
            throw new JSONException("remote_id");
        }
        if (!work.has("revision") || work.isNull("revision")) {
            throw new JSONException("revision");
        }
        if (!work.has("deleted") || work.isNull("deleted")) {
            throw new JSONException("deleted");
        }
        return new BookDatabase.RemoteWork(
                remoteId,
                work.getLong("revision"),
                work.getBoolean("deleted"),
                text(work, "title"),
                text(work, "author"),
                text(work, "publisher"),
                text(work, "description"),
                text(work, "series"),
                longOrNull(work, "last_read"),
                parseGenres(work),
                parseEditions(work));
    }

    private static List<String> parseGenres(JSONObject work) throws JSONException {
        if (!work.has("genres") || work.isNull("genres")) {
            throw new JSONException("genres");
        }
        JSONArray genres = work.getJSONArray("genres");
        ArrayList<String> out = new ArrayList<String>();
        for (int i = 0; i < genres.length(); i++) {
            if (genres.isNull(i)) continue;
            out.add(genres.getString(i));
        }
        return out;
    }

    private static List<BookDatabase.RemoteEdition> parseEditions(JSONObject work)
            throws JSONException {
        if (!work.has("editions") || work.isNull("editions")) {
            throw new JSONException("editions");
        }
        JSONArray editions = work.getJSONArray("editions");
        ArrayList<BookDatabase.RemoteEdition> out =
                new ArrayList<BookDatabase.RemoteEdition>();
        for (int i = 0; i < editions.length(); i++) {
            JSONObject edition = editions.getJSONObject(i);
            String format = text(edition, "format");
            if (format == null || format.length() == 0) {
                throw new JSONException("format");
            }
            out.add(new BookDatabase.RemoteEdition(
                    format,
                    text(edition, "remote_key"),
                    longOrNull(edition, "size_bytes"),
                    text(edition, "content_hash")));
        }
        return out;
    }

    /** Missing or JSON null becomes Java null. An empty string stays empty. */
    private static String text(JSONObject object, String key) throws JSONException {
        if (!object.has(key) || object.isNull(key)) return null;
        return object.getString(key);
    }

    private static Long longOrNull(JSONObject object, String key) throws JSONException {
        if (!object.has(key) || object.isNull(key)) return null;
        return Long.valueOf(object.getLong(key));
    }
}
