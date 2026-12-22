package com.crystaltides.core.modules;

import com.crystaltides.core.modules.MarketServer.Stack;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ovh.mythmc.banco.api.items.BancoItem;
import ovh.mythmc.banco.api.items.BancoItemRegistry;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Objects;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The change that is given in coins, with the registry of Banco. */
class BancoCoinsTest {

    private static final long[] VALUES = {1, 100, 10_000, 1_000_000, 100_000_000, 10_000_000_000L};

    @Test
    @DisplayName("Solo cuentan las monedas de Banco, no una pepita normal ni una renombrada")
    void ignoresForgedCoins() {
        ItemStack[] contents = inventory(new Stack(Material.GOLD_NUGGET, 64, ""), new Stack(Material.GOLD_NUGGET, 64, "Killucoin de Iridio"),
                FakeBanco.coin(100, 2), FakeBanco.coin(10_000_000_000L, 64));
        assertEquals(200 + 64 * 10_000_000_000L, BancoCoins.value(contents));
        assertEquals("GOLD_NUGGET 64 |GOLD_NUGGET 64 Killucoin de Iridio", describe(BancoCoins.take(contents, BancoCoins.value(contents))));
        assertNull(BancoCoins.take(inventory(new Stack(Material.GOLD_NUGGET, 64, "Killucoin de Cobre")), 1));
    }

    @Test
    @DisplayName("Paga con las monedas que hay y solo cambia una si hace falta")
    void breaksOneCoinAtMost() {
        ItemStack[] contents = inventory(FakeBanco.coin(1, 64), FakeBanco.coin(1, 64), FakeBanco.coin(100, 1), FakeBanco.coin(10_000, 1));
        assertEquals("GOLD_NUGGET 28 copper|GOLD_NUGGET 1 gold", describe(BancoCoins.take(contents, 200)).replace("GOLD_NUGGET 64 copper|", ""));
        assertEquals("GOLD_NUGGET 64 copper|GOLD_NUGGET 64 copper|GOLD_NUGGET 1 gold", describe(BancoCoins.take(contents, 100)));
        assertEquals(10_228 - 9_999, BancoCoins.value(BancoCoins.take(contents, 9_999)));
        assertNull(BancoCoins.take(contents, 10_229));
    }

    @Test
    @DisplayName("Si el cambio o la retirada no caben, no se toca nada")
    void needsRoomForEveryCoin() {
        ItemStack[] full = new ItemStack[36];
        Arrays.fill(full, new Stack(Material.STONE, 64, ""));
        full[0] = FakeBanco.coin(100, 2);
        String before = describe(full);
        assertNull(BancoCoins.take(full, 1), "99 de cobre necesitan dos montones y no queda sitio");
        assertNull(BancoCoins.give(full, 1));
        assertEquals("GOLD_NUGGET 64 silver", describe(BancoCoins.give(full, 6_200)).split("\\|")[0]);
        assertNull(BancoCoins.give(full, 6_300));
        assertEquals(before, describe(full));
        full[1] = null;
        full[0] = FakeBanco.coin(100, 1);
        assertEquals(99, BancoCoins.value(BancoCoins.take(full, 1)));
    }

    @Test
    @DisplayName("Con cualquier inventario y cantidad, el valor cambia exactamente en esa cantidad")
    void isAlwaysExact() {
        Random random = new Random(20261222);
        int possible = 0;
        for (int round = 0; round < 20_000; round++) {
            ItemStack[] contents = randomInventory(random);
            String before = describe(contents);
            long value = BancoCoins.value(contents);
            boolean take = random.nextBoolean();
            long amount = take && value > 0 && random.nextInt(4) > 0 ? random.nextLong(value) + 1
                    : random.nextLong(VALUES[random.nextInt(6)] * 70) + 1;
            ItemStack[] after = take ? BancoCoins.take(contents, amount) : BancoCoins.give(contents, amount);
            assertEquals(before, describe(contents), "el original no cambia");
            if (after == null) {
                // Without room, or without enough coins. With both, it is always possible.
                long free = Arrays.stream(contents).filter(Objects::isNull).count();
                assertTrue(take ? amount > value || free < 12 : free < 12 || amount > 60 * VALUES[5], before + " " + amount);
                continue;
            }
            possible++;
            assertEquals(take ? value - amount : value + amount, BancoCoins.value(after), before + " " + amount);
            assertArrayEquals(others(contents), others(after), "los demás objetos no cambian");
            for (ItemStack stack : after) assertTrue(stack == null || stack.getAmount() >= 1 && stack.getAmount() <= 64);
        }
        assertTrue(possible > 10_000, "posibles: " + possible);
    }

    @Test
    @DisplayName("Las denominaciones salen de Banco, y las que no son KC enteros no cuentan")
    void followsTheRegistry() {
        BancoItem half = coin("half", "0.5");
        BancoItem priceless = coin("priceless", "1e30");
        BancoItem free = coin("free", "0");
        BancoItem five = coin("five", "5.00");
        BancoItemRegistry.instance.register(half, priceless, free, five);
        try {
            ItemStack[] contents = inventory(half.asItemStack(10), priceless.asItemStack(1), free.asItemStack(3), five.asItemStack(2));
            assertEquals(10, BancoCoins.value(contents));
            assertEquals("GOLD_NUGGET 1 five|GOLD_NUGGET 2 copper", describe(BancoCoins.give(new ItemStack[36], 7)));
        } finally {
            BancoItemRegistry.instance.unregister(half, priceless, free, five);
        }
        assertNotNull(BancoCoins.give(new ItemStack[36], 7));
        BancoItem copper = BancoItemRegistry.instance.getByItemStack(FakeBanco.coin(1, 1));
        BancoItemRegistry.instance.unregister(copper);
        try {
            assertNull(BancoCoins.give(new ItemStack[36], 150), "sin la moneda de 1 no hay cambio exacto");
            assertNull(BancoCoins.take(inventory(FakeBanco.coin(100, 1)), 50));
        } finally {
            BancoItemRegistry.instance.register(copper);
        }
    }

    private static BancoItem coin(String name, String value) {
        return new BancoItem() {
            @Override
            public BigDecimal value() {
                return new BigDecimal(value);
            }

            @Override
            public ItemStack asItemStack(int amount) {
                return new Stack(Material.GOLD_NUGGET, amount, name);
            }
        };
    }

    private static ItemStack[] inventory(ItemStack... stacks) {
        return Arrays.copyOf(stacks, 36);
    }

    private static ItemStack[] randomInventory(Random random) {
        ItemStack[] contents = new ItemStack[36];
        int empty = random.nextInt(4);
        for (int slot = 0; slot < 36; slot++) {
            int kind = random.nextInt(8);
            if (kind < empty * 2) continue;
            contents[slot] = kind == 7 ? new Stack(Material.STONE, 1 + random.nextInt(64), "")
                    : FakeBanco.coin(VALUES[Math.min(5, kind)], 1 + random.nextInt(64));
        }
        return contents;
    }

    private static String[] others(ItemStack[] contents) {
        return Arrays.stream(contents).filter(stack -> stack != null && stack.getType() != Material.GOLD_NUGGET)
                .map(FakeBanco::describe).toArray(String[]::new);
    }

    private static String describe(ItemStack[] contents) {
        return String.join("|", Arrays.stream(contents).filter(Objects::nonNull).map(FakeBanco::describe).map(String::stripTrailing)
                .map(text -> text.matches("\\S+ \\d+") ? text + " " : text).toList()).stripTrailing();
    }
}
