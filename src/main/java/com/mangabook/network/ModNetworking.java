package com.mangabook.network;

import com.mangabook.MangaBookMod;
import com.mangabook.component.MangaBookData;
import com.mangabook.converter.BookStorage;
import com.mangabook.item.MangaBookItem;
import com.mangabook.registry.ModComponents;
import com.mangabook.registry.ModItems;
import io.netty.buffer.ByteBuf;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ModNetworking {
    public static final int MAX_PAGE_BYTES = 8 * 1024 * 1024;
    public static final int MAX_CODE_BYTES = 512 * 1024;
    public static final int SERVER_MODE_FABRIC = 1;
    public static final int SERVER_MODE_PAPER = 2;

    private static final PageChunkAssembler SERVER_ASSEMBLER = new PageChunkAssembler();
    private static final PageChunkAssembler SERVER_CODE_ASSEMBLER = new PageChunkAssembler();

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MangaBook-ServerIO");
        t.setDaemon(true);
        return t;
    });

    private ModNetworking() {
    }

    public static void register() {
        // Shared cross-platform v2 channels (identical wire format for Fabric AND Paper plugins, all <= 28 KB!)
        PayloadTypeRegistry.serverboundPlay().register(GiveMangaBookPayload.TYPE, GiveMangaBookPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(UpdateBookPagePayload.TYPE, UpdateBookPagePayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(UploadPageChunkPayload.TYPE, UploadPageChunkPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(UploadCodeChunkPayload.TYPE, UploadCodeChunkPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(RequestPageImagePayload.TYPE, RequestPageImagePayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(BookActionPayload.TYPE, BookActionPayload.STREAM_CODEC);

        PayloadTypeRegistry.clientboundPlay().register(ServerHelloPayload.TYPE, ServerHelloPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(OpenBookPayload.TYPE, OpenBookPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SendPageChunkPayload.TYPE, SendPageChunkPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(BookActionResultPayload.TYPE, BookActionResultPayload.STREAM_CODEC);

        // Fabric-only vanilla WrittenBook item transfer
        PayloadTypeRegistry.serverboundPlay().registerLarge(
                GiveVanillaBookPayload.TYPE,
                GiveVanillaBookPayload.STREAM_CODEC,
                MAX_PAGE_BYTES
        );

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            if (ServerPlayNetworking.canSend(handler, ServerHelloPayload.TYPE)) {
                sender.sendPacket(new ServerHelloPayload(SERVER_MODE_FABRIC));
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(GiveMangaBookPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            MangaBookData data = payload.data();
            if (data == null || !data.isValid()) return;

            context.server().execute(() -> {
                if (!player.isCreative()) {
                    if (!consumeItemFromPlayer(player, ModItems.BLANK_MANGA_BOOK)) {
                        player.sendSystemMessage(
                                Component.literal("[Mag Book] ").withStyle(ChatFormatting.GOLD)
                                        .append(Component.literal("You need a Blank Mag Book in your inventory! Craft one with Book + Ink Sac + Paper.")
                                                .withStyle(ChatFormatting.RED))
                        );
                        return;
                    }
                }

                ItemStack bookStack = MangaBookItem.createStack(data);
                if (!player.addItem(bookStack)) {
                    player.drop(bookStack, false);
                }
                player.level().playSound(
                        null,
                        player.getX(),
                        player.getY(),
                        player.getZ(),
                        SoundEvents.BOOK_PUT,
                        SoundSource.PLAYERS,
                        0.8f,
                        1.05f
                );

                IO_EXECUTOR.submit(() -> {
                    try {
                        BookStorage.saveMetadata(data);
                    } catch (IOException e) {
                        MangaBookMod.LOGGER.warn("Failed to save server metadata for {}", data.bookId(), e);
                    }
                });
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(GiveVanillaBookPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            ItemStack stack = payload.bookStack();
            if (stack == null || stack.isEmpty() || !stack.is(Items.WRITTEN_BOOK)) return;

            context.server().execute(() -> {
                if (!player.isCreative()) {
                    boolean consumed = consumeItemFromPlayer(player, ModItems.BLANK_MANGA_BOOK)
                            || consumeItemFromPlayer(player, Items.WRITABLE_BOOK);
                    if (!consumed) {
                        player.sendSystemMessage(
                                Component.literal("[Mag Book] ").withStyle(ChatFormatting.GOLD)
                                        .append(Component.literal("You need a Blank Mag Book or Book and Quill for each vanilla book volume!")
                                                .withStyle(ChatFormatting.RED))
                        );
                        return;
                    }
                }

                if (!player.addItem(stack.copy())) {
                    player.drop(stack.copy(), false);
                }
                player.level().playSound(
                        null,
                        player.getX(),
                        player.getY(),
                        player.getZ(),
                        SoundEvents.BOOK_PUT,
                        SoundSource.PLAYERS,
                        0.8f,
                        1.0f
                );
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UpdateBookPagePayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> {
                for (InteractionHand hand : InteractionHand.values()) {
                    ItemStack held = player.getItemInHand(hand);
                    if (held.is(ModItems.MANGA_BOOK)) {
                        MangaBookData existing = MangaBookItem.getBookData(held);
                        if (existing != null && existing.bookId().equals(payload.bookId())) {
                            held.set(ModComponents.MANGA_BOOK_DATA, existing.withReadingState(
                                    payload.currentPage(),
                                    payload.rightToLeft(),
                                    payload.twoPageSpread()
                            ));
                            held.remove(ModComponents.LEGACY_MANGA_BOOK_DATA);
                            return;
                        }
                    }
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UploadPageChunkPayload.TYPE, (payload, context) -> {
            if (payload.data() == null || payload.data().length == 0
                    || payload.data().length > PageChunkAssembler.CHUNK_SIZE + 1024) {
                return;
            }
            String safeId = BookStorage.sanitizeBookId(payload.bookId());
            int pageIdx = payload.pageIndex();
            if (pageIdx < 0 || pageIdx > 5000) return;

            String key = safeId + ":" + pageIdx;
            byte[] complete = SERVER_ASSEMBLER.acceptChunk(key, payload.chunkIndex(), payload.totalChunks(), payload.data());
            if (complete != null && complete.length <= MAX_PAGE_BYTES) {
                IO_EXECUTOR.submit(() -> {
                    try {
                        if (!BookStorage.hasPage(safeId, pageIdx)) {
                            BookStorage.writePageBytes(safeId, pageIdx, complete);
                        }
                    } catch (IOException e) {
                        MangaBookMod.LOGGER.warn("Failed to store uploaded page {} of {}", pageIdx, safeId, e);
                    }
                });
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(UploadCodeChunkPayload.TYPE, (payload, context) -> {
            if (payload.data() == null || payload.data().length == 0
                    || payload.data().length > PageChunkAssembler.CHUNK_SIZE + 1024) {
                return;
            }
            String safeId = BookStorage.sanitizeBookId(payload.bookId());
            String key = "code:" + safeId;
            byte[] complete = SERVER_CODE_ASSEMBLER.acceptChunk(key, payload.chunkIndex(), payload.totalChunks(), payload.data());
            if (complete != null && complete.length <= MAX_CODE_BYTES) {
                String codeText = new String(complete, StandardCharsets.UTF_8);
                String lang = payload.language() == null ? "php" : payload.language();
                String author = context.player().getName().getString();
                IO_EXECUTOR.submit(() -> {
                    try {
                        BookStorage.saveCode(safeId, safeId, author, lang, codeText);
                    } catch (IOException e) {
                        MangaBookMod.LOGGER.warn("Failed saving uploaded code for {}", safeId, e);
                    }
                });
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(RequestPageImagePayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            String safeId = BookStorage.sanitizeBookId(payload.bookId());
            int pageIdx = payload.pageIndex();
            if (pageIdx < 0 || pageIdx > 5000) return;

            IO_EXECUTOR.submit(() -> {
                try {
                    byte[] bytes = BookStorage.readPageBytes(safeId, pageIdx);
                    if (bytes != null && bytes.length > 0 && bytes.length <= MAX_PAGE_BYTES) {
                        List<byte[]> chunks = PageChunkAssembler.split(bytes);
                        int total = chunks.size();
                        for (int c = 0; c < total; c++) {
                            int chunkIdx = c;
                            byte[] chunkData = chunks.get(c);
                            context.server().execute(() -> {
                                if (ServerPlayNetworking.canSend(player, SendPageChunkPayload.TYPE)) {
                                    ServerPlayNetworking.send(player,
                                            new SendPageChunkPayload(safeId, pageIdx, chunkIdx, total, chunkData));
                                }
                            });
                        }
                    }
                } catch (IOException e) {
                    MangaBookMod.LOGGER.warn("Failed to serve page {} of {}", pageIdx, safeId, e);
                }
            });
        });
    }

    private static boolean consumeItemFromPlayer(ServerPlayer player, Item targetItem) {
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack held = player.getItemInHand(hand);
            if (held.is(targetItem) && !held.isEmpty()) {
                held.shrink(1);
                return true;
            }
        }
        Inventory inv = player.getInventory();
        int size = inv.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack slot = inv.getItem(i);
            if (slot.is(targetItem) && !slot.isEmpty()) {
                slot.shrink(1);
                return true;
            }
        }
        return false;
    }

    // --- Payload definitions (exact wire format shared with MangaBookPaper!) ---

    public record ServerHelloPayload(int serverMode) implements CustomPacketPayload {
        public static final Type<ServerHelloPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "server_hello_v2"));

        public static final StreamCodec<ByteBuf, ServerHelloPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public ServerHelloPayload decode(ByteBuf buf) {
                return new ServerHelloPayload(ByteBufCodecs.VAR_INT.decode(buf));
            }

            @Override
            public void encode(ByteBuf buf, ServerHelloPayload value) {
                ByteBufCodecs.VAR_INT.encode(buf, value.serverMode());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record OpenBookPayload(MangaBookData data) implements CustomPacketPayload {
        public static final Type<OpenBookPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "open_book_v2"));

        public static final StreamCodec<ByteBuf, OpenBookPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public OpenBookPayload decode(ByteBuf buf) {
                return new OpenBookPayload(MangaBookData.STREAM_CODEC.decode(buf));
            }

            @Override
            public void encode(ByteBuf buf, OpenBookPayload value) {
                MangaBookData.STREAM_CODEC.encode(buf, value.data());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record GiveMangaBookPayload(MangaBookData data, boolean consumeBlankBook) implements CustomPacketPayload {
        public static final Type<GiveMangaBookPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "give_manga_book_v2"));

        public static final StreamCodec<ByteBuf, GiveMangaBookPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public GiveMangaBookPayload decode(ByteBuf buf) {
                MangaBookData data = MangaBookData.STREAM_CODEC.decode(buf);
                boolean consume = ByteBufCodecs.BOOL.decode(buf);
                return new GiveMangaBookPayload(data, consume);
            }

            @Override
            public void encode(ByteBuf buf, GiveMangaBookPayload value) {
                MangaBookData.STREAM_CODEC.encode(buf, value.data());
                ByteBufCodecs.BOOL.encode(buf, value.consumeBlankBook());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record GiveVanillaBookPayload(ItemStack bookStack) implements CustomPacketPayload {
        public static final Type<GiveVanillaBookPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "give_vanilla_book_v2"));

        public static final StreamCodec<RegistryFriendlyByteBuf, GiveVanillaBookPayload> STREAM_CODEC =
                StreamCodec.composite(
                        ItemStack.STREAM_CODEC,
                        GiveVanillaBookPayload::bookStack,
                        GiveVanillaBookPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record UpdateBookPagePayload(
            String bookId,
            int currentPage,
            boolean rightToLeft,
            boolean twoPageSpread
    ) implements CustomPacketPayload {
        public static final Type<UpdateBookPagePayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "update_book_page_v2"));

        public static final StreamCodec<ByteBuf, UpdateBookPagePayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public UpdateBookPagePayload decode(ByteBuf buf) {
                String id = ByteBufCodecs.STRING_UTF8.decode(buf);
                int page = ByteBufCodecs.VAR_INT.decode(buf);
                boolean rtl = ByteBufCodecs.BOOL.decode(buf);
                boolean spread = ByteBufCodecs.BOOL.decode(buf);
                return new UpdateBookPagePayload(id, page, rtl, spread);
            }

            @Override
            public void encode(ByteBuf buf, UpdateBookPagePayload value) {
                ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
                ByteBufCodecs.VAR_INT.encode(buf, value.currentPage());
                ByteBufCodecs.BOOL.encode(buf, value.rightToLeft());
                ByteBufCodecs.BOOL.encode(buf, value.twoPageSpread());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record UploadPageChunkPayload(
            String bookId,
            int pageIndex,
            int chunkIndex,
            int totalChunks,
            byte[] data
    ) implements CustomPacketPayload {
        public static final Type<UploadPageChunkPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "upload_page_chunk_v2"));

        public static final StreamCodec<ByteBuf, UploadPageChunkPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public UploadPageChunkPayload decode(ByteBuf buf) {
                String id = ByteBufCodecs.STRING_UTF8.decode(buf);
                int pageIdx = ByteBufCodecs.VAR_INT.decode(buf);
                int chunkIdx = ByteBufCodecs.VAR_INT.decode(buf);
                int total = ByteBufCodecs.VAR_INT.decode(buf);
                byte[] bytes = ByteBufCodecs.BYTE_ARRAY.decode(buf);
                return new UploadPageChunkPayload(id, pageIdx, chunkIdx, total, bytes);
            }

            @Override
            public void encode(ByteBuf buf, UploadPageChunkPayload value) {
                ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
                ByteBufCodecs.VAR_INT.encode(buf, value.pageIndex());
                ByteBufCodecs.VAR_INT.encode(buf, value.chunkIndex());
                ByteBufCodecs.VAR_INT.encode(buf, value.totalChunks());
                ByteBufCodecs.BYTE_ARRAY.encode(buf, value.data());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record UploadCodeChunkPayload(
            String bookId,
            String language,
            int chunkIndex,
            int totalChunks,
            byte[] data
    ) implements CustomPacketPayload {
        public static final Type<UploadCodeChunkPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "upload_code_chunk_v2"));

        public static final StreamCodec<ByteBuf, UploadCodeChunkPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public UploadCodeChunkPayload decode(ByteBuf buf) {
                String id = ByteBufCodecs.STRING_UTF8.decode(buf);
                String lang = ByteBufCodecs.STRING_UTF8.decode(buf);
                int chunkIdx = ByteBufCodecs.VAR_INT.decode(buf);
                int total = ByteBufCodecs.VAR_INT.decode(buf);
                byte[] bytes = ByteBufCodecs.BYTE_ARRAY.decode(buf);
                return new UploadCodeChunkPayload(id, lang, chunkIdx, total, bytes);
            }

            @Override
            public void encode(ByteBuf buf, UploadCodeChunkPayload value) {
                ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
                ByteBufCodecs.STRING_UTF8.encode(buf, value.language() == null ? "php" : value.language());
                ByteBufCodecs.VAR_INT.encode(buf, value.chunkIndex());
                ByteBufCodecs.VAR_INT.encode(buf, value.totalChunks());
                ByteBufCodecs.BYTE_ARRAY.encode(buf, value.data());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record RequestPageImagePayload(String bookId, int pageIndex) implements CustomPacketPayload {
        public static final Type<RequestPageImagePayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "request_page_v2"));

        public static final StreamCodec<ByteBuf, RequestPageImagePayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public RequestPageImagePayload decode(ByteBuf buf) {
                String id = ByteBufCodecs.STRING_UTF8.decode(buf);
                int idx = ByteBufCodecs.VAR_INT.decode(buf);
                return new RequestPageImagePayload(id, idx);
            }

            @Override
            public void encode(ByteBuf buf, RequestPageImagePayload value) {
                ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
                ByteBufCodecs.VAR_INT.encode(buf, value.pageIndex());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record SendPageChunkPayload(
            String bookId,
            int pageIndex,
            int chunkIndex,
            int totalChunks,
            byte[] data
    ) implements CustomPacketPayload {
        public static final Type<SendPageChunkPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "send_page_chunk_v2"));

        public static final StreamCodec<ByteBuf, SendPageChunkPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public SendPageChunkPayload decode(ByteBuf buf) {
                String id = ByteBufCodecs.STRING_UTF8.decode(buf);
                int pageIdx = ByteBufCodecs.VAR_INT.decode(buf);
                int chunkIdx = ByteBufCodecs.VAR_INT.decode(buf);
                int total = ByteBufCodecs.VAR_INT.decode(buf);
                byte[] bytes = ByteBufCodecs.BYTE_ARRAY.decode(buf);
                return new SendPageChunkPayload(id, pageIdx, chunkIdx, total, bytes);
            }

            @Override
            public void encode(ByteBuf buf, SendPageChunkPayload value) {
                ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId());
                ByteBufCodecs.VAR_INT.encode(buf, value.pageIndex());
                ByteBufCodecs.VAR_INT.encode(buf, value.chunkIndex());
                ByteBufCodecs.VAR_INT.encode(buf, value.totalChunks());
                ByteBufCodecs.BYTE_ARRAY.encode(buf, value.data());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static final int ACTION_TYPE_GIVE = 0;
    public static final int ACTION_TYPE_COMMAND = 1;

    public record BookActionPayload(
            int requestId,
            String bookId,
            int actionType,
            String target,
            int amount,
            boolean logToConsole
    ) implements CustomPacketPayload {
        public static final Type<BookActionPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "book_action_v2"));

        public static final StreamCodec<ByteBuf, BookActionPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public BookActionPayload decode(ByteBuf buf) {
                int reqId = ByteBufCodecs.VAR_INT.decode(buf);
                String id = ByteBufCodecs.STRING_UTF8.decode(buf);
                int type = ByteBufCodecs.VAR_INT.decode(buf);
                String target = ByteBufCodecs.STRING_UTF8.decode(buf);
                int amt = ByteBufCodecs.VAR_INT.decode(buf);
                boolean log = ByteBufCodecs.BOOL.decode(buf);
                return new BookActionPayload(reqId, id, type, target, amt, log);
            }

            @Override
            public void encode(ByteBuf buf, BookActionPayload value) {
                ByteBufCodecs.VAR_INT.encode(buf, value.requestId());
                ByteBufCodecs.STRING_UTF8.encode(buf, value.bookId() == null ? "" : value.bookId());
                ByteBufCodecs.VAR_INT.encode(buf, value.actionType());
                ByteBufCodecs.STRING_UTF8.encode(buf, value.target() == null ? "" : value.target());
                ByteBufCodecs.VAR_INT.encode(buf, value.amount());
                ByteBufCodecs.BOOL.encode(buf, value.logToConsole());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record BookActionResultPayload(
            int requestId,
            boolean ok,
            String output
    ) implements CustomPacketPayload {
        public static final Type<BookActionResultPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(MangaBookMod.MOD_ID, "book_action_result_v2"));

        public static final StreamCodec<ByteBuf, BookActionResultPayload> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public BookActionResultPayload decode(ByteBuf buf) {
                int reqId = ByteBufCodecs.VAR_INT.decode(buf);
                boolean ok = ByteBufCodecs.BOOL.decode(buf);
                String out = ByteBufCodecs.STRING_UTF8.decode(buf);
                return new BookActionResultPayload(reqId, ok, out);
            }

            @Override
            public void encode(ByteBuf buf, BookActionResultPayload value) {
                ByteBufCodecs.VAR_INT.encode(buf, value.requestId());
                ByteBufCodecs.BOOL.encode(buf, value.ok());
                ByteBufCodecs.STRING_UTF8.encode(buf, value.output() == null ? "" : value.output());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
