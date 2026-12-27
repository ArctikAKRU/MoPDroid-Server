package org.loa.companion.core;

/** Pure Back-navigation policy for the tabbed companion Activity. */
public final class NavigationBack {
    public static final int ROOT_TAB = 0;
    public static final int NO_TARGET = -1;

    private NavigationBack() {
    }

    /** The subscreen that Back shows, or empty if it shows a tab. */
    public static String parent(String subscreen) {
        if ("config-edit".equals(subscreen)) {
            return "configs";
        }
        return "configs".equals(subscreen) || "network".equals(subscreen) ||
                "database".equals(subscreen) ? "advanced" : "";
    }

    /**
     * Returns the tab that Back must show, or NO_TARGET when already at the
     * root. A subscreen returns to the tab that opened it; any other tab
     * returns to Home; the Home root never finishes the Activity.
     */
    public static int backTarget(int activeTab, String activeSubscreen,
                                 int subscreenReturnTab) {
        if (activeSubscreen != null && !activeSubscreen.isEmpty()) {
            if (subscreenReturnTab >= 0 && subscreenReturnTab <= 3) {
                return subscreenReturnTab;
            }
            return ROOT_TAB;
        }
        if (activeTab >= 0 && activeTab <= 3 && activeTab != ROOT_TAB) {
            return ROOT_TAB;
        }
        return NO_TARGET;
    }
}
