package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

/**
 * Pure policy for deciding whether selecting a browse section (e.g. Home) should reuse the
 * already-rendered feed instead of clearing the adapter and refetching over the network.
 */
public final class BrowseSectionReloadPolicy {
    private BrowseSectionReloadPolicy() {}

    /**
     * Skip wiping and reloading when the requested section is already selected and either already
     * has items rendered or is currently mid-load (also eliminates upstream's cold-start double
     * Home fetch between {@code refreshSections()} and {@code onViewInitialized()}).
     */
    public static boolean shouldSkipReload(int currentSectionId,
                                           int targetSectionId,
                                           boolean sectionSelected,
                                           boolean isEmpty,
                                           boolean isLoading) {
        return sectionSelected
                && currentSectionId == targetSectionId
                && (!isEmpty || isLoading);
    }
}
