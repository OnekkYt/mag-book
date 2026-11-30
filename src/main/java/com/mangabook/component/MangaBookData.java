package com.mangabook.component;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

public record MangaBookData(
        String bookId,
        String title,
        String author,
        int pageCount,
        boolean rightToLeft,
        boolean twoPageSpread,
        int currentPage
) {
    public static final MangaBookData EMPTY = new MangaBookData("", "Empty Manga Book", "", 0, true, true, 0);

    public static final Codec<MangaBookData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.fieldOf("book_id").forGetter(MangaBookData::bookId),
            Codec.STRING.fieldOf("title").forGetter(MangaBookData::title),
            Codec.STRING.optionalFieldOf("author", "Unknown").forGetter(MangaBookData::author),
            Codec.INT.fieldOf("page_count").forGetter(MangaBookData::pageCount),
            Codec.BOOL.optionalFieldOf("right_to_left", true).forGetter(MangaBookData::rightToLeft),
            Codec.BOOL.optionalFieldOf("two_page_spread", true).forGetter(MangaBookData::twoPageSpread),
            Codec.INT.optionalFieldOf("current_page", 0).forGetter(MangaBookData::currentPage)
    ).apply(instance, MangaBookData::new));

    public static final StreamCodec<ByteBuf, MangaBookData> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public MangaBookData decode(ByteBuf buf) {
            String bookId = ByteBufCodecs.STRING_UTF8.decode(buf);
            String title = ByteBufCodecs.STRING_UTF8.decode(buf);
            String author = ByteBufCodecs.STRING_UTF8.decode(buf);
            int pageCount = ByteBufCodecs.VAR_INT.decode(buf);
            boolean rightToLeft = ByteBufCodecs.BOOL.decode(buf);
            boolean twoPageSpread = ByteBufCodecs.BOOL.decode(buf);
            int currentPage = ByteBufCodecs.VAR_INT.decode(buf);
            return new MangaBookData(bookId, title, author, pageCount, rightToLeft, twoPageSpread, currentPage);
        }

        @Override
        public void encode(ByteBuf buf, MangaBookData value) {
            ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.title());
            ByteBufCodecs.STRING_UTF8.encode(buf, value.author());
            ByteBufCodecs.VAR_INT.encode(buf, value.pageCount());
            ByteBufCodecs.BOOL.encode(buf, value.rightToLeft());
            ByteBufCodecs.BOOL.encode(buf, value.twoPageSpread());
            ByteBufCodecs.VAR_INT.encode(buf, value.currentPage());
        }
    };

    public boolean isValid() {
        return bookId != null && !bookId.isBlank() && pageCount > 0;
    }

    public MangaBookData withReadingState(int newPage, boolean newRtl, boolean newSpread) {
        int clamped = pageCount <= 0 ? 0 : Math.max(0, Math.min(newPage, pageCount - 1));
        return new MangaBookData(bookId, title, author, pageCount, newRtl, newSpread, clamped);
    }
}
