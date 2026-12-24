package com.mystipixel.royaltrade.util;

import java.util.Locale;

/** Coin amounts as players type them. */
public final class Amounts {

    private Amounts() {
    }

    /** Reads {@code 1500}, {@code 1,500}, {@code $1.5k}, {@code 2m} or {@code 1b}. NaN when it isn't an amount. */
    public static double parse(String typed) {
        String text = typed.replace(",", "").replace("$", "").strip().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return Double.NaN;
        }
        double factor = switch (text.charAt(text.length() - 1)) {
            case 'k' -> 1e3;
            case 'm' -> 1e6;
            case 'b' -> 1e9;
            default -> 1;
        };
        try {
            double amount = Double.parseDouble(factor == 1 ? text : text.substring(0, text.length() - 1));
            // parseDouble accepts "NaN" and "Infinity"
            return Double.isFinite(amount * factor) && amount >= 0 ? amount * factor : Double.NaN;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}
