package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.OptionCategory;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.OptionItem;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure (Android-free) searchable index of the settings screens: build entries from the option
 * categories a settings presenter produces, then filter them by a typed query.
 *
 * What becomes an entry:
 *  - the section itself (e.g. "Player");
 *  - a section's category header (e.g. "Seek interval");
 *  - a single-choice (radio) category: ONE entry, titled by the category, showing the current value;
 *    its option labels are searchable but don't clutter the results (typing "hindi" finds
 *    "Language", not 90 separate rows). This matches how the phone UI renders such a category, as
 *    one value row or slider;
 *  - every option of a checkbox / switch / button / string list, individually.
 */
final class SettingsSearchIndex {
    private static final int MAX_RESULTS = 80;

    private SettingsSearchIndex() {
    }

    static final class Entry {
        /** Position of the owning section in the Settings list; the jump re-opens that section. */
        final int sectionPos;
        final String section;
        /** Category header the setting sits under, or "" when it's a top-level switch/button. */
        final String category;
        final String title;
        /** Description or, for a single-choice category, the current value. */
        final String summary;
        /** Searchable-only text (a single-choice category's option labels). */
        final String extra;
        /** The option row to land on, or "" to land on the category (or the section when both empty). */
        final String optionTitle;

        Entry(int sectionPos, String section, String category, String title, String summary,
              String extra, String optionTitle) {
            this.sectionPos = sectionPos;
            this.section = section;
            this.category = category;
            this.title = title;
            this.summary = summary;
            this.extra = extra;
            this.optionTitle = optionTitle;
        }

        boolean isSectionOnly() {
            return category.isEmpty() && optionTitle.isEmpty() && title.equals(section);
        }

        /** "Section" or "Section > Category" under the result title. */
        String breadcrumb() {
            if (isSectionOnly()) {
                return "";
            }
            if (!category.isEmpty() && !category.equals(title)) {
                return section + " › " + category;
            }
            return section;
        }
    }

    static Entry section(int sectionPos, CharSequence title) {
        String t = str(title);
        return new Entry(sectionPos, t, "", t, "", "", "");
    }

    /** Entries for one section's categories (as captured from its presenter's show()). */
    static List<Entry> fromCategories(int sectionPos, CharSequence sectionTitle,
                                      List<OptionCategory> categories) {
        List<Entry> out = new ArrayList<>();
        if (categories == null) {
            return out;
        }
        String section = str(sectionTitle);
        for (OptionCategory category : categories) {
            if (category == null || category.options == null || category.options.isEmpty()
                    || category.type == OptionCategory.TYPE_COMMENTS
                    || category.type == OptionCategory.TYPE_CHAT
                    || category.type == OptionCategory.TYPE_LONG_TEXT) {
                continue;
            }
            String catTitle = str(category.title);
            if (category.type == OptionCategory.TYPE_RADIO_LIST && !catTitle.isEmpty()) {
                StringBuilder labels = new StringBuilder();
                String current = "";
                for (OptionItem option : category.options) {
                    labels.append(str(option.getTitle())).append(' ');
                    if (current.isEmpty() && option.isSelected()) {
                        current = str(option.getTitle());
                    }
                }
                out.add(new Entry(sectionPos, section, catTitle, catTitle, current, labels.toString(), ""));
                continue;
            }
            boolean single = category.type == OptionCategory.TYPE_SINGLE_SWITCH
                    || category.type == OptionCategory.TYPE_SINGLE_BUTTON;
            if (!single && !catTitle.isEmpty()) {
                out.add(new Entry(sectionPos, section, catTitle, catTitle, "", "", ""));
            }
            for (OptionItem option : category.options) {
                String title = str(option.getTitle());
                if (title.isEmpty()) {
                    continue;
                }
                out.add(new Entry(sectionPos, section, catTitle, title, str(option.getDescription()), "", title));
            }
        }
        return out;
    }

    /**
     * Off-heap resident Rust search index (v0.6.0). On Android, the pre-folded flat bytes, title
     * ranges, and dedup table live completely off the Java ART heap in Rust native memory, so each
     * keystroke runs fold + score + title-prefix tie-break + dedup + sort in ONE tiny JNI call
     * returning at most 80 matching indices (eliminating the ~100 KB Java `byte[]` copy per
     * keystroke and 600+ `foldedTitles` Strings). Falls back to pure Java on host JVM unit tests.
     */
    static final class CompiledIndex {
        final List<Entry> entries;
        boolean residentInRust;
        // Fallback fields lazily populated on host JVM or if the resident Rust index was cleared.
        byte[] foldedFlatIndex;
        String[] foldedTitles;
        int[] dedupKeyId;
        final int uniqueKeyCount;

        CompiledIndex(List<Entry> entries) {
            this.entries = entries != null ? entries : Collections.emptyList();
            int n = this.entries.size();
            String[] titles = new String[n];
            String[] contexts = new String[n];
            String[] summaries = new String[n];
            String[] extras = new String[n];
            int[] keyIds = new int[n];
            int nextId = populateArrays(this.entries, titles, contexts, summaries, extras, keyIds);
            this.uniqueKeyCount = nextId;
            if (TubeTubeRustBridge.isNativeLoaded()
                    && TubeTubeRustBridge.settingsIndexBuild(titles, contexts, summaries, extras, keyIds, nextId)) {
                this.residentInRust = true;
                this.foldedFlatIndex = null;
                this.foldedTitles = null;
                this.dedupKeyId = null;
            } else {
                this.residentInRust = false;
                this.dedupKeyId = keyIds;
                this.foldedFlatIndex = TubeTubeRustBridge.buildFoldedSettingsIndex(titles, contexts, summaries, extras);
                this.foldedTitles = TubeTubeRustBridge.extractFoldedTitles(this.foldedFlatIndex, n);
            }
        }

        private static int populateArrays(List<Entry> entries, String[] titles, String[] contexts,
                                          String[] summaries, String[] extras, int[] keyIds) {
            int n = entries.size();
            Map<String, Integer> keyToId = new HashMap<>(n * 2);
            int nextId = 0;
            for (int i = 0; i < n; i++) {
                Entry e = entries.get(i);
                titles[i] = e.title;
                contexts[i] = e.category + " " + e.section;
                summaries[i] = e.summary;
                extras[i] = e.extra;
                String dedupKey = e.section + "\u0001" + e.category + "\u0001" + e.title;
                Integer existing = keyToId.get(dedupKey);
                if (existing == null) {
                    existing = nextId++;
                    keyToId.put(dedupKey, existing);
                }
                keyIds[i] = existing;
            }
            return nextId;
        }

        /** Rebuilds the resident Rust index if background memory trim cleared it while Settings stayed open. */
        boolean rebuildRustIndex() {
            if (!TubeTubeRustBridge.isNativeLoaded()) {
                return false;
            }
            int n = entries.size();
            String[] titles = new String[n];
            String[] contexts = new String[n];
            String[] summaries = new String[n];
            String[] extras = new String[n];
            int[] keyIds = new int[n];
            int nextId = populateArrays(entries, titles, contexts, summaries, extras, keyIds);
            if (TubeTubeRustBridge.settingsIndexBuild(titles, contexts, summaries, extras, keyIds, nextId)) {
                residentInRust = true;
                return true;
            }
            return false;
        }

        void ensureJavaFallback() {
            if (foldedFlatIndex != null && foldedTitles != null && dedupKeyId != null) {
                return;
            }
            int n = entries.size();
            String[] titles = new String[n];
            String[] contexts = new String[n];
            String[] summaries = new String[n];
            String[] extras = new String[n];
            int[] keyIds = new int[n];
            populateArrays(entries, titles, contexts, summaries, extras, keyIds);
            this.dedupKeyId = keyIds;
            this.foldedFlatIndex = TubeTubeRustBridge.buildFoldedSettingsIndex(titles, contexts, summaries, extras);
            this.foldedTitles = TubeTubeRustBridge.extractFoldedTitles(this.foldedFlatIndex, n);
        }

        List<Entry> filter(String query) {
            return filterWithCompiled(this, query);
        }

        void release() {
            if (residentInRust) {
                TubeTubeRustBridge.settingsIndexClear();
            }
        }
    }

    static CompiledIndex compile(List<Entry> all) {
        return new CompiledIndex(all);
    }

    /**
     * Entries matching {@code query}: every whitespace-separated word must appear (Vietnamese
     * diacritic-insensitive, case-insensitive, plus 1-edit typo fuzzy fallback via native Rust core).
     * Title hits rank first, then category/section, then summary, then option labels; ties keep
     * the settings' own order.
     */
    static List<Entry> filter(List<Entry> all, String query) {
        if (all == null || all.isEmpty() || query == null || query.trim().isEmpty()) {
            return new ArrayList<>();
        }
        return filterWithCompiled(new CompiledIndex(all), query);
    }

    private static List<Entry> filterWithCompiled(CompiledIndex compiled, String query) {
        List<Entry> out = new ArrayList<>();
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty() || compiled.entries.isEmpty()) {
            return out;
        }
        int n = compiled.entries.size();
        if (compiled.residentInRust) {
            int[] hitIndices = TubeTubeRustBridge.settingsIndexQuery(trimmed, MAX_RESULTS);
            if (hitIndices == null && compiled.rebuildRustIndex()) {
                hitIndices = TubeTubeRustBridge.settingsIndexQuery(trimmed, MAX_RESULTS);
            }
            if (hitIndices != null) {
                for (int idx : hitIndices) {
                    if (idx >= 0 && idx < n) {
                        out.add(compiled.entries.get(idx));
                    }
                }
                return out;
            }
            // Transparent fallback if native index could not be queried.
            compiled.residentInRust = false;
            compiled.ensureJavaFallback();
        }
        compiled.ensureJavaFallback();
        String foldedQuery = TubeTubeRustBridge.foldText(trimmed).trim();
        if (foldedQuery.isEmpty()) {
            return out;
        }
        int firstSpace = 0;
        while (firstSpace < foldedQuery.length() && !Character.isWhitespace(foldedQuery.charAt(firstSpace))) {
            firstSpace++;
        }
        String foldedFirstWord = foldedQuery.substring(0, firstSpace);
        if (foldedFirstWord.isEmpty()) {
            return out;
        }
        int[] rawScores = TubeTubeRustBridge.scoreSettingsFlat(compiled.foldedFlatIndex, trimmed);
        if (rawScores == null || rawScores.length < n) {
            return out;
        }

        long[] packed = new long[n];
        int matchCount = 0;
        boolean[] seen = new boolean[compiled.uniqueKeyCount];
        for (int i = 0; i < n; i++) {
            int raw = rawScores[i];
            if (raw < 0) {
                continue;
            }
            int keyId = compiled.dedupKeyId[i];
            if (seen[keyId]) {
                continue;
            }
            seen[keyId] = true;
            int rank = raw * 2;
            String ft = compiled.foldedTitles[i];
            if (raw == 0 && (ft == null || !ft.startsWith(foldedFirstWord))) {
                rank = 1; // exact title starting with first word beats substring title match
            }
            packed[matchCount++] = (((long) rank) << 32) | (i & 0xFFFFFFFFL);
        }
        Arrays.sort(packed, 0, matchCount);
        int limit = Math.min(matchCount, MAX_RESULTS);
        for (int i = 0; i < limit; i++) {
            out.add(compiled.entries.get((int) packed[i]));
        }
        return out;
    }

    private static String str(CharSequence text) {
        return text == null ? "" : text.toString().trim();
    }
}
