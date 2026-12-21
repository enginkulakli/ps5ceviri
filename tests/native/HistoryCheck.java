import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.lang.reflect.Method;
import org.json.JSONArray;

/** Run on disposable Android CI emulator against the release APK's actual classes. */
public final class HistoryCheck {
    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        Class<?> cls = Class.forName("expo.modules.ps5translator.RecentTranslations");
        Object history = cls.getField("INSTANCE").get(null);
        Method read = cls.getMethod("read", File.class);
        Method record = cls.getMethod("record", File.class, List.class, String.class, String.class);
        Method clear = cls.getMethod("clear", File.class);
        var pair = Class.forName("kotlin.Pair").getConstructor(Object.class, Object.class);
        List<Object> rows = new ArrayList<>();
        for (int i = 0; i < 56; i++) rows.add(pair.newInstance("Line " + i, "Satır " + i));
        record.invoke(history, dir, rows, "en", "tr");
        if (new JSONArray((String) read.invoke(history, dir)).length() != 50) throw new AssertionError("limit");
        if (!clear.invoke(history, dir).equals(50) || !read.invoke(history, dir).equals("[]")) throw new AssertionError("clear");
        rows.clear();
        rows.add(pair.newInstance("Watch your back!", "Arkayı kolla!"));
        rows.add(pair.newInstance("Empty", ""));
        record.invoke(history, dir, rows, "en", "tr");
        record.invoke(history, dir, rows, "en", "tr");
        JSONArray saved = new JSONArray((String) read.invoke(history, dir));
        if (saved.length() != 1 || !saved.getJSONObject(0).getString("translated_text").equals("Arkayı kolla!"))
            throw new AssertionError("deduplication");
        System.out.println("Release history: real write, limit, delete, blank result, duplicate and reload passed");
        System.exit(0);
    }
}
