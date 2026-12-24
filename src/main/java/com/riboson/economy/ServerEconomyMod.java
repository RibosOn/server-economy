package com.riboson.economy;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.Rarity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Server Economy - Fabric mod for Minecraft 26.4.1
 * Commands: /balance, /sell [amount], /buy <item> [amount], /ah [list|buy|sell|cancel]
 */
public class ServerEconomyMod implements ModInitializer {
    public static final String MOD_ID = "server_economy";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    // Player balances (UUID -> dollars)
    private static final Map<UUID, Long> BALANCES = new ConcurrentHashMap<>();

    // Auction House listings
    private static final List<AuctionListing> AUCTIONS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger NEXT_AUCTION_ID = new AtomicInteger(1);

    // Fixed sell prices per item
    private static final Map<String, Long> SELL_PRICES = Map.ofEntries(
            Map.entry("minecraft:gold_ingot", 100L),
            Map.entry("minecraft:diamond", 500L),
            Map.entry("minecraft:emerald", 700L),
            Map.entry("minecraft:netherite_ingot", 1000L),
            Map.entry("minecraft:iron_ingot", 50L),
            Map.entry("minecraft:copper_ingot", 25L),
            Map.entry("minecraft:coal", 10L),
            Map.entry("minecraft:lapis_lazuli", 25L),
            Map.entry("minecraft:amethyst_shard", 250L),
            // Modded ruby support (common IDs)
            Map.entry("ruby", 750L)
    );

    public record AuctionListing(int id, UUID seller, String sellerName, ItemStack stack, long price) {}

    @Override
    public void onInitialize() {
        LOGGER.info("Server Economy initialized!");

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            // /balance
            dispatcher.register(CommandManager.literal("balance")
                    .executes(ctx -> {
                        ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                        long bal = getBalance(player.getUuid());
                        player.sendMessage(Text.literal("Balance: $" + bal).formatted(Formatting.GREEN), false);
                        return 1;
                    }));

            // /sell [amount]  (sells the item currently in your main hand)
            dispatcher.register(CommandManager.literal("sell")
                    .executes(ctx -> sellHand(ctx.getSource(), -1))
                    .then(CommandManager.argument("amount", IntegerArgumentType.integer(1, 64))
                            .executes(ctx -> sellHand(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "amount")))));

            // /buy <item_id> [amount]
            dispatcher.register(CommandManager.literal("buy")
                    .then(CommandManager.argument("item", StringArgumentType.string())
                            .executes(ctx -> buyItem(ctx.getSource(), StringArgumentType.getString(ctx, "item"), 1))
                            .then(CommandManager.argument("amount", IntegerArgumentType.integer(1, 64))
                                    .executes(ctx -> buyItem(
                                            ctx.getSource(),
                                            StringArgumentType.getString(ctx, "item"),
                                            IntegerArgumentType.getInteger(ctx, "amount"))))));

            // /ah [list | sell <price> | buy <id> | cancel <id>]
            dispatcher.register(CommandManager.literal("ah")
                    .executes(ctx -> listAuctions(ctx.getSource()))
                    .then(CommandManager.literal("list")
                            .executes(ctx -> listAuctions(ctx.getSource())))
                    .then(CommandManager.literal("sell")
                            .then(CommandManager.argument("price", LongArgumentType.longArg(1))
                                    .executes(ctx -> createAuction(ctx.getSource(), LongArgumentType.getLong(ctx, "price")))))
                    .then(CommandManager.literal("buy")
                            .then(CommandManager.argument("id", IntegerArgumentType.integer(1))
                                    .executes(ctx -> buyAuction(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id")))))
                    .then(CommandManager.literal("cancel")
                            .then(CommandManager.argument("id", IntegerArgumentType.integer(1))
                                    .executes(ctx -> cancelAuction(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "id"))))));
        });
    }

    private static long getBalance(UUID uuid) {
        return BALANCES.getOrDefault(uuid, 0L);
    }

    private static void addBalance(UUID uuid, long amount) {
        BALANCES.put(uuid, getBalance(uuid) + amount);
    }

    private static long getSellPrice(Item item) {
        Identifier id = Registries.ITEM.getId(item);
        String key = id.toString();
        if (SELL_PRICES.containsKey(key)) {
            return SELL_PRICES.get(key);
        }
        // Match modded ruby items like <modid>:ruby
        if (id.getPath().equals("ruby") || id.getPath().endsWith("_ruby")) {
            return 750L;
        }
        return -1L;
    }

    private static long getBuyPrice(Item item) {
        if (item == Items.DRAGON_EGG) return -1L; // Explicitly banned

        Identifier id = Registries.ITEM.getId(item);
        String path = id.getPath();

        // Mythic / mod items / netherite / trident
        if (!id.getNamespace().equals("minecraft")
                || path.contains("netherite")
                || item == Items.TRIDENT
                || item.getDefaultStack().getRarity() == Rarity.EPIC) {
            return 50_000L;
        }

        Rarity rarity = item.getDefaultStack().getRarity();
        return switch (rarity) {
            case COMMON -> 50L;
            case UNCOMMON -> 100L;
            case RARE -> 500L;
            case EPIC -> 3_000L;
        };
    }

    private static int sellHand(ServerCommandSource source, int requestedAmount) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        ItemStack stack = player.getMainHandStack();
        if (stack.isEmpty()) {
            player.sendMessage(Text.literal("Hold an item in your main hand to sell it.").formatted(Formatting.RED), false);
            return 0;
        }

        long unitPrice = getSellPrice(stack.getItem());
        if (unitPrice <= 0) {
            player.sendMessage(Text.literal("This item cannot be sold to the server shop.").formatted(Formatting.RED), false);
            return 0;
        }

        int count = requestedAmount < 0 ? stack.getCount() : Math.min(requestedAmount, stack.getCount());
        long total = unitPrice * count;
        stack.decrement(count);
        addBalance(player.getUuid(), total);

        player.sendMessage(Text.literal("Sold " + count + "x " + stack.getName().getString()
                + " for $" + total + ". New balance: $" + getBalance(player.getUuid())).formatted(Formatting.GREEN), false);
        return 1;
    }

    private static int buyItem(ServerCommandSource source, String rawId, int amount) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        String fullId = rawId.contains(":") ? rawId : "minecraft:" + rawId;
        Identifier id = Identifier.tryParse(fullId);
        if (id == null || !Registries.ITEM.containsId(id)) {
            player.sendMessage(Text.literal("Unknown item: " + fullId).formatted(Formatting.RED), false);
            return 0;
        }

        Item item = Registries.ITEM.get(id);
        if (item == Items.DRAGON_EGG) {
            player.sendMessage(Text.literal("The Dragon Egg cannot be bought!").formatted(Formatting.RED), false);
            return 0;
        }

        long unitPrice = getBuyPrice(item);
        long total = unitPrice * amount;
        long balance = getBalance(player.getUuid());

        if (balance < total) {
            player.sendMessage(Text.literal("Not enough money! Need $" + total + ", you have $" + balance + ".").formatted(Formatting.RED), false);
            return 0;
        }

        addBalance(player.getUuid(), -total);
        ItemStack given = new ItemStack(item, amount);
        if (!player.getInventory().insertStack(given)) {
            player.dropItem(given, false);
        }

        player.sendMessage(Text.literal("Bought " + amount + "x " + given.getName().getString()
                + " for $" + total + ". Balance: $" + getBalance(player.getUuid())).formatted(Formatting.GREEN), false);
        return 1;
    }

    private static int listAuctions(ServerCommandSource source) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        if (AUCTIONS.isEmpty()) {
            player.sendMessage(Text.literal("The Auction House is empty.").formatted(Formatting.YELLOW), false);
            return 1;
        }

        player.sendMessage(Text.literal("=== Auction House ===").formatted(Formatting.GOLD), false);
        for (AuctionListing l : AUCTIONS) {
            player.sendMessage(Text.literal(
                    "#" + l.id() + " | " + l.stack().getCount() + "x " + l.stack().getName().getString()
                            + " — $" + l.price() + " (by " + l.sellerName() + ")"
            ).formatted(Formatting.WHITE), false);
        }
        return 1;
    }

    private static int createAuction(ServerCommandSource source, long price) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        ItemStack stack = player.getMainHandStack();
        if (stack.isEmpty()) {
            player.sendMessage(Text.literal("Hold an item in your main hand to list it on /ah.").formatted(Formatting.RED), false);
            return 0;
        }

        ItemStack copy = stack.copy();
        stack.setCount(0);
        int id = NEXT_AUCTION_ID.getAndIncrement();
        AUCTIONS.add(new AuctionListing(id, player.getUuid(), player.getName().getString(), copy, price));

        player.sendMessage(Text.literal("Listed #" + id + ": " + copy.getCount() + "x " + copy.getName().getString()
                + " for $" + price + " on the Auction House!").formatted(Formatting.GREEN), false);
        return 1;
    }

    private static int buyAuction(ServerCommandSource source, int id) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayerEntity buyer = source.getPlayerOrThrow();
        Optional<AuctionListing> opt = AUCTIONS.stream().filter(l -> l.id() == id).findFirst();
        if (opt.isEmpty()) {
            buyer.sendMessage(Text.literal("Auction #" + id + " not found.").formatted(Formatting.RED), false);
            return 0;
        }

        AuctionListing listing = opt.get();
        if (listing.seller().equals(buyer.getUuid())) {
            buyer.sendMessage(Text.literal("You can't buy your own listing. Use /ah cancel " + id).formatted(Formatting.RED), false);
            return 0;
        }

        long bal = getBalance(buyer.getUuid());
        if (bal < listing.price()) {
            buyer.sendMessage(Text.literal("Not enough money! Need $" + listing.price() + ", you have $" + bal + ".").formatted(Formatting.RED), false);
            return 0;
        }

        AUCTIONS.remove(listing);
        addBalance(buyer.getUuid(), -listing.price());
        addBalance(listing.seller(), listing.price());

        ItemStack item = listing.stack().copy();
        if (!buyer.getInventory().insertStack(item)) {
            buyer.dropItem(item, false);
        }

        buyer.sendMessage(Text.literal("Bought auction #" + id + " for $" + listing.price() + "!").formatted(Formatting.GREEN), false);
        ServerPlayerEntity seller = source.getServer().getPlayerManager().getPlayer(listing.seller());
        if (seller != null) {
            seller.sendMessage(Text.literal(buyer.getName().getString() + " bought your auction #" + id + " for $" + listing.price() + "!").formatted(Formatting.GOLD), false);
        }
        return 1;
    }

    private static int cancelAuction(ServerCommandSource source, int id) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        Optional<AuctionListing> opt = AUCTIONS.stream().filter(l -> l.id() == id).findFirst();
        if (opt.isEmpty()) {
            player.sendMessage(Text.literal("Auction #" + id + " not found.").formatted(Formatting.RED), false);
            return 0;
        }

        AuctionListing listing = opt.get();
        if (!listing.seller().equals(player.getUuid())) {
            player.sendMessage(Text.literal("You can only cancel your own listings.").formatted(Formatting.RED), false);
            return 0;
        }

        AUCTIONS.remove(listing);
        ItemStack returned = listing.stack().copy();
        if (!player.getInventory().insertStack(returned)) {
            player.dropItem(returned, false);
        }
        player.sendMessage(Text.literal("Cancelled auction #" + id + " and returned your item.").formatted(Formatting.YELLOW), false);
        return 1;
    }
}
