package com.maplecode.steadyrec;

import java.util.Arrays;
import java.util.List;

public final class AppPickerFilterTest {
    private static final class Item {
        final String label, pkg;
        Item(String label, String pkg) { this.label = label; this.pkg = pkg; }
    }

    public static void main(String[] args) {
        List<Item> apps = Arrays.asList(new Item("和平精英", "com.tencent.tmgp.pubgmhd"),
                new Item("PUBG MOBILE", "com.pubg.krmobile"), new Item("哔哩哔哩", "tv.danmaku.bili"));
        assertCount(apps, "", 3);
        assertCount(apps, "和平", 1);
        assertCount(apps, "PUBG", 2);
        assertCount(apps, "PUBG mobile", 1);
        assertCount(apps, "com.tencent", 1);
        assertCount(apps, "  COM.PUBG  krmobile  ", 1);
        assertCount(apps, "pubg no-such-app", 0);
        assertCount(apps, "bili", 1);
        System.out.println("PASS: app picker filters names and package IDs by multiple tokens");
    }

    private static void assertCount(List<Item> apps, String query, int expected) {
        int count = AppPickerFilter.filter(apps, i -> i.label, i -> i.pkg, query).size();
        if (count != expected) throw new AssertionError("search " + query + " expected " + expected + " got " + count);
    }
}
