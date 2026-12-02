package com.mangabook.converter;

public record ConversionOptions(
        String title,
        String author,
        boolean rightToLeft,
        boolean twoPageSpread,
        boolean autoSplitTallStrips,
        boolean autoSplitDoubleSpreads,
        boolean trimMargins,
        int maxPageHeight
) {
    public static final int DEFAULT_MAX_PAGE_HEIGHT = 1800;
    public static final int DEFAULT_PDF_PAGE_HEIGHT = 2400;

    public static ConversionOptions defaults(String title, String author) {
        return new ConversionOptions(
                title,
                author,
                true,
                true,
                true,
                false,
                false,
                DEFAULT_MAX_PAGE_HEIGHT
        );
    }
}
