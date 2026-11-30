package com.mangabook.converter;

import java.util.Comparator;

/**
 * Natural alphanumeric comparator so manga chapters and pages sort properly:
 * e.g., page_2.png comes before page_10.png, ch1 comes before ch10.
 */
public final class NaturalOrderComparator implements Comparator<String> {
    public static final NaturalOrderComparator INSTANCE = new NaturalOrderComparator();

    private NaturalOrderComparator() {
    }

    @Override
    public int compare(String a, String b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;

        int ia = 0;
        int ib = 0;
        int lenA = a.length();
        int lenB = b.length();

        while (ia < lenA && ib < lenB) {
            char ca = a.charAt(ia);
            char cb = b.charAt(ib);

            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int startA = ia;
                while (ia < lenA && Character.isDigit(a.charAt(ia))) ia++;
                int startB = ib;
                while (ib < lenB && Character.isDigit(b.charAt(ib))) ib++;

                // Skip leading zeros for numeric comparison
                int nzA = startA;
                while (nzA < ia - 1 && a.charAt(nzA) == '0') nzA++;
                int nzB = startB;
                while (nzB < ib - 1 && b.charAt(nzB) == '0') nzB++;

                int digitsA = ia - nzA;
                int digitsB = ib - nzB;
                if (digitsA != digitsB) {
                    return Integer.compare(digitsA, digitsB);
                }
                for (int k = 0; k < digitsA; k++) {
                    char da = a.charAt(nzA + k);
                    char db = b.charAt(nzB + k);
                    if (da != db) {
                        return Character.compare(da, db);
                    }
                }
                // If numerically equal, prefer shorter zero-padding
                int rawLenA = ia - startA;
                int rawLenB = ib - startB;
                if (rawLenA != rawLenB) {
                    return Integer.compare(rawLenA, rawLenB);
                }
            } else {
                char la = Character.toLowerCase(ca);
                char lb = Character.toLowerCase(cb);
                if (la != lb) {
                    return Character.compare(la, lb);
                }
                ia++;
                ib++;
            }
        }
        return Integer.compare(lenA - ia, lenB - ib);
    }
}
