package io.github.curton;

/**
 * Galois Field GF(2^16) arithmetic using primitive polynomial
 * x^16 + x^12 + x^3 + x + 1 (hex 0x1100B, reduction poly 0x100B).
 * Primitive element α = 2.
 *
 * <p>Log/exp tables are stored as {@code char} (16-bit unsigned) rather than
 * {@code int}: values never exceed 65535, and halving the table footprint
 * (768 KiB → 384 KiB) keeps them resident in L2 far more reliably.
 *
 * <p>The tables are compiled into {@link Gf216Tables} as string chunks; class
 * initialization copies them with {@link String#getChars}, which takes a few
 * milliseconds instead of the ~45 ms an interpreted arithmetic build would need.
 * A cheap sanity check detects gross corruption; if it fails, the tables are
 * rebuilt arithmetically as a fallback.
 */
public final class GF216 {
    private static final int FIELD_SIZE = 65536;       // 2^16
    public static final int MULTIPLICATIVE_ORDER = 65535; // 2^16 - 1
    private static final int REDUCE_POLY = 0x100B;      // lower 16 bits of primitive poly
    private static final int ALPHA = 2;                  // primitive element

    // expTable[i] = α^i mod poly, for i = 0..131069 (double-sized for wrap-around)
    private static final char[] expTable = new char[2 * MULTIPLICATIVE_ORDER];
    // logTable[v] = log_α(v); entry 0 is unused (multiply/divide guard against zero)
    private static final char[] logTable = new char[FIELD_SIZE];

    static {
        if (!loadEmbeddedTables()) {
            computeTables();
        }
    }

    private GF216() {} // utility class

    /**
     * Copy the tables embedded in {@link Gf216Tables}. Returns false (so the caller
     * can fall back to arithmetic) when the payload is malformed or fails a sanity
     * check.
     */
    private static boolean loadEmbeddedTables() {
        try {
            int offset = 0;
            for (String chunk : Gf216Tables.LOG_CHUNKS) {
                chunk.getChars(0, chunk.length(), logTable, offset);
                offset += chunk.length();
            }
            if (offset != FIELD_SIZE) return false;

            offset = 0;
            for (String chunk : Gf216Tables.EXP_CHUNKS) {
                chunk.getChars(0, chunk.length(), expTable, offset);
                offset += chunk.length();
            }
            if (offset != MULTIPLICATIVE_ORDER) return false;

            // Spot check; the full table is validated by the test suite.
            if (expTable[0] != 1 || expTable[1] != 2 || expTable[2] != 4 || expTable[3] != 8
                    || logTable[1] != 0 || logTable[2] != 1 || logTable[4] != 2 || logTable[8] != 3) {
                return false;
            }

            System.arraycopy(expTable, 0, expTable, MULTIPLICATIVE_ORDER, MULTIPLICATIVE_ORDER);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Fallback: build both tables arithmetically (slow, interpreted). */
    private static void computeTables() {
        int val = 1;
        for (int i = 0; i < MULTIPLICATIVE_ORDER; i++) {
            expTable[i] = (char) val;
            expTable[i + MULTIPLICATIVE_ORDER] = (char) val; // wrap-around
            logTable[val] = (char) i;
            // Multiply by α (2) in GF(2^16)
            val = (val << 1) ^ ((val & 0x8000) != 0 ? REDUCE_POLY : 0);
            val &= 0xFFFF; // keep 16 bits
        }
    }

    /** Addition in GF(2^16) is XOR. */
    public static int add(int a, int b) {
        return (a ^ b) & 0xFFFF;
    }

    /** Subtraction is same as addition in GF(2^16). */
    public static int subtract(int a, int b) {
        return add(a, b);
    }

    /** Multiplication using log/exp tables. */
    public static int multiply(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return expTable[logTable[a] + logTable[b]];
    }

    /** Division: a / b in GF(2^16). Throws if b == 0. */
    public static int divide(int a, int b) {
        if (b == 0) throw new ArithmeticException("Division by zero in GF(2^16)");
        if (a == 0) return 0;
        int diff = logTable[a] - logTable[b];
        if (diff < 0) diff += MULTIPLICATIVE_ORDER;
        return expTable[diff];
    }

    /** Multiplicative inverse: a^(-1) = a^(65534). */
    public static int inverse(int a) {
        if (a == 0) throw new ArithmeticException("Inverse of zero in GF(2^16)");
        return expTable[MULTIPLICATIVE_ORDER - logTable[a]];
    }

    /** Evaluate polynomial at point x using Horner's method. */
    public static int evaluatePolynomial(int[] coefficients, int x) {
        int result = 0;
        for (int i = coefficients.length - 1; i >= 0; i--) {
            result = multiply(result, x) ^ (coefficients[i] & 0xFFFF);
        }
        return result;
    }

    /** Get primitive element α = 2. */
    public static int getAlpha() {
        return ALPHA;
    }

    /** Get α^i for given exponent i (mod 65535). */
    public static int exp(int i) {
        return expTable[i % MULTIPLICATIVE_ORDER];
    }

    /** Get log_α(v). Throws if v == 0. */
    public static int log(int v) {
        if (v == 0) throw new ArithmeticException("log(0) undefined");
        return logTable[v];
    }
}
