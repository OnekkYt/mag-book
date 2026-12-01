package com.mangabook.component;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

/**
 * Mag Book v2 metadata component (backwards-compatible with legacy v1 books).
 */
public record MangaBookData(
        int formatVersion,
        String bookId,
        String title,
        String author,
        int pageCount,
        boolean rightToLeft,
        boolean twoPageSpread,
        int currentPage,
        String contentType,
        String codeLanguage
) {
    public static final int FORMAT_VERSION = 2;
    public static final String TYPE_PAGES = "PAGES";
    public static final String TYPE_VIDEO = "VIDEO";
    public static final String TYPE_CODE = "CODE";

    public static final MangaBookData EMPTY = new MangaBookData(
            FORMAT_VERSION, "", "Empty Mag Book", "", 0, true, true, 0, TYPE_PAGES, ""
    );

    public static MangaBookData pages(
            String bookId,
            String title,
            String author,
            int pageCount,
            boolean rightToLeft,
            boolean twoPageSpread,
            int currentPage
    ) {
        return new MangaBookData(FORMAT_VERSION, bookId, title, author, pageCount, rightToLeft, twoPageSpread, currentPage, TYPE_PAGES, "");
    }

    public static MangaBookData video(String bookId, String title, String author, int previewPages) {
        return new MangaBookData(FORMAT_VERSION, bookId, title, author, Math.max(1, previewPages), false, false, 0, TYPE_VIDEO, "");
    }

    public static MangaBookData code(String bookId, String title, String author, String language) {
        return new MangaBookData(FORMAT_VERSION, bookId, title, author, 1, false, false, 0, TYPE_CODE,
                language == null || language.isBlank() ? "php" : language.toLowerCase());
    }

    public static final Codec<MangaBookData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.optionalFieldOf("format_version", 1).forGetter(MangaBookData::formatVersion),
            Codec.STRING.fieldOf("book_id").forGetter(MangaBookData::bookId),
            Codec.STRING.fieldOf("title").forGetter(MangaBookData::title),
            Codec.STRING.optionalFieldOf("author", "Unknown").forGetter(MangaBookData::author),
            Codec.INT.fieldOf("page_count").forGetter(MangaBookData::pageCount),
            Codec.BOOL.optionalFieldOf("right_to_left", true).forGetter(MangaBookData::rightToLeft),
            Codec.BOOL.optionalFieldOf("two_page_spread", true).forGetter(MangaBookData::twoPageSpread),
            Codec.INT.optionalFieldOf("current_page", 0).forGetter(MangaBookData::currentPage),
            Codec.STRING.optionalFieldOf("content_type", TYPE_PAGES).forGetter(MangaBookData::contentType),
            Codec.STRING.optionalFieldOf("code_language", "").forGetter(MangaBookData::codeLanguage)
    ).apply(instance, MangaBookData::new));

    public static final StreamCodec<ByteBuf, MangaBookData> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public MangaBookData decode(ByteBuf buf) {
            int formatVersion = ByteBufCodecs.VAR_INT.decode(buf);
            String bookId = ByteBufCodecs.STRING_UTF8.decode(buf);
            String title = ByteBufCodecs.STRING_UTF8.decode(buf);
            String author = ByteBufCodecs.STRING_UTF8.decode(buf);
            int pageCount = ByteBufCodecs.VAR_INT.decode(buf);
            boolean rightToLeft = ByteBufCodecs.BOOL.decode(buf);
            boolean twoPageSpread = ByteBufCodecs.BOOL.decode(buf);
            int currentPage = ByteBufCodecs.VAR_INT.decode(buf);
            String contentType = ByteBufCodecs.STRING_UTF8.decode(buf);
            String codeLanguage = ByteBufCodecs.STRING_UTF8.decode(buf);
            return new MangaBookData(formatVersion, bookId, title, author, pageCount, rightToLeft, twoPageSpread, currentPage, contentType, codeLanguage);
        }

        @Override
        public void encode(ByteBuf buf, MangaBookData value) {
            ByteBufCodecs.VAR_INT.encode(buf, value.formatVersion());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.title());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.author());
            ByteBufCodecs.VAR_INT.encode(buf, value.pageCount());
            ByteBufCodecs.BOOL.encode(buf, value.rightToLeft());
            ByteBufCodecs.BOOL.encode(buf, value.twoPageSpread());
            ByteBufCodecs.VAR_INT.encode(buf, value.currentPage());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.contentType() == null ? TYPE_PAGES : value.contentType());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.codeLanguage() == null ? "" : value.codeLanguage());
        }
    };

    public boolean isValid() {
        return formatVersion >= 1 && formatVersion <= FORMAT_VERSION && bookId != null && !bookId.isBlank() && pageCount > 0;
    }

    public boolean isVideo() {
        return TYPE_VIDEO.equalsIgnoreCase(contentType);
    }

    public boolean isCode() {
        return TYPE_CODE.equalsIgnoreCase(contentType);
    }

    public MangaBookData withReadingState(int newPage, boolean newRtl, boolean newSpread) {
        int clamped = pageCount <= 0 ? 0 : Math.max(0, Math.min(newPage, pageCount - 1));
        return new MangaBookData(FORMAT_VERSION, bookId, title, author, pageCount, newRtl, newSpread, clamped,
                contentType == null || contentType.isBlank() ? TYPE_PAGES : contentType,
                codeLanguage == null ? "" : codeLanguage);
    }
}
