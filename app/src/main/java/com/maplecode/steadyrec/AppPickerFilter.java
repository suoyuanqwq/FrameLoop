package com.maplecode.steadyrec;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Search only the already vetted launcher list; case folding uses locale-independent rules. */
final class AppPickerFilter {
    private AppPickerFilter() {}

    static boolean matches(String label, String packageName, String query) {
        if (query == null || query.trim().isEmpty()) return true;
        String left = label.toLowerCase(Locale.ROOT);
        String right = packageName.toLowerCase(Locale.ROOT);
        for (String token : query.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!left.contains(token) && !right.contains(token)) return false;
        }
        return true;
    }

    static <T> List<T> filter(List<T> choices, java.util.function.Function<T, String> labels,
                             java.util.function.Function<T, String> packages, String query) {
        if (query == null || query.trim().isEmpty()) return choices;
        ArrayList<T> found = new ArrayList<>();
        for (T item : choices) if (matches(labels.apply(item), packages.apply(item), query)) found.add(item);
        return found;
    }
}
