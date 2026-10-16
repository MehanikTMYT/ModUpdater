package dev.mehanik.modupdater.standalone;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Manifest model: what a client should have in its mods folder. */
public record ManifestData(List<Entry> files, List<String> remove)
{
    /**
     * @param name file name in the mods folder
     * @param sha256 lowercase hex content hash
     * @param size byte size, -1 if unknown
     * @param url absolute URL or relative to the manifest URL
     * @param side client, server or both
     * @param modIds mod ids declared by the jar (used to find older versions under other file names)
     */
    public record Entry(String name, String sha256, long size, String url, String side, List<String> modIds)
    {
    }

    @SuppressWarnings("unchecked")
    public static ManifestData parse(final String json)
    {
        final Map<String, Object> root = (Map<String, Object>) Json.parse(json);
        final List<Entry> files = new ArrayList<>();
        for (final Object o : (List<Object>) root.getOrDefault("files", List.of()))
        {
            final Map<String, Object> f = (Map<String, Object>) o;
            final List<String> ids = new ArrayList<>();
            for (final Object id : (List<Object>) f.getOrDefault("modIds", List.of()))
            {
                ids.add(String.valueOf(id));
            }
            files.add(new Entry(
                (String) f.get("name"),
                f.get("sha256") == null ? null : ((String) f.get("sha256")).toLowerCase(java.util.Locale.ROOT),
                f.get("size") instanceof Number n ? n.longValue() : -1L,
                (String) f.get("url"),
                f.get("side") == null ? "both" : (String) f.get("side"),
                ids));
        }
        final List<String> remove = new ArrayList<>();
        for (final Object o : (List<Object>) root.getOrDefault("remove", List.of()))
        {
            remove.add(String.valueOf(o));
        }
        return new ManifestData(files, remove);
    }

    public String toJson()
    {
        final Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1L);
        final List<Object> list = new ArrayList<>();
        for (final Entry e : files)
        {
            final Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", e.name());
            f.put("sha256", e.sha256());
            f.put("size", e.size());
            f.put("url", e.url());
            f.put("side", e.side());
            f.put("modIds", new ArrayList<Object>(e.modIds()));
            list.add(f);
        }
        root.put("files", list);
        root.put("remove", new ArrayList<Object>(remove));
        return Json.write(root);
    }
}
