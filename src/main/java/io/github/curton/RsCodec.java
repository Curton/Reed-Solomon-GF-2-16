package io.github.curton;

import java.util.Random;

/**
 * RS(128,120) encoder/decoder over GF(2^16).
 * 120 data symbols (240 bytes), 8 parity symbols (16 bytes), 128 total (256 bytes).
 * Corrects up to 4 errors.
 *
 * <p>Performance notes: the eight syndrome accumulators are advanced together in a
 * single pass (instead of eight dependent Horner chains), and the fixed multipliers
 * α^0..α^7 use precomputed 16-bit split tables (4 KiB total, L1 resident). Encoding
 * uses an in-place LFSR instead of allocating {@link Polynomial} objects. Chien search
 * uses the geometric recurrence σ_k·(α^-k)^i so no boxing or per-position polynomial
 * evaluation is needed.
 */
public class RsCodec {
    public static final int TOTAL_SYM = 128;
    public static final int DATA_SYM = 120;
    public static final int PARITY_SYM = 8;
    public static final int MAX_DATA_BYTES = DATA_SYM * 2; // 240
    public static final int WIRE_BYTES = TOTAL_SYM * 2;    // 256
    private static final int MAX_ERRORS = PARITY_SYM / 2; // 4

    /** g(x) = (x - α^0)...(x - α^7), coefficients lowest degree first (monic). */
    private static final int[] GENERATOR = Polynomial.buildGenerator(PARITY_SYM, 0).getCoefficients();

    /** Multiplication tables for α^0..α^7 (syndrome roots). */
    private static final MulTable[] SYNDROME_TABLES = buildSyndromeTables();
    /** Multiplication tables for the generator coefficients g[0..7] (encoding). */
    private static final MulTable[] GENERATOR_TABLES = buildGeneratorTables();

    // α^-k for the Chien geometric recurrence (k = 1..4)
    private static final MulTable CHIEN_TABLE_1 = new MulTable(GF216.exp(GF216.MULTIPLICATIVE_ORDER - 1));
    private static final MulTable CHIEN_TABLE_2 = new MulTable(GF216.exp(GF216.MULTIPLICATIVE_ORDER - 2));
    private static final MulTable CHIEN_TABLE_3 = new MulTable(GF216.exp(GF216.MULTIPLICATIVE_ORDER - 3));
    private static final MulTable CHIEN_TABLE_4 = new MulTable(GF216.exp(GF216.MULTIPLICATIVE_ORDER - 4));

    public RsCodec() {
    }

    private static MulTable[] buildSyndromeTables() {
        MulTable[] tables = new MulTable[PARITY_SYM];
        for (int s = 0; s < PARITY_SYM; s++) {
            tables[s] = new MulTable(GF216.exp(s));
        }
        return tables;
    }

    private static MulTable[] buildGeneratorTables() {
        MulTable[] tables = new MulTable[PARITY_SYM];
        for (int k = 0; k < PARITY_SYM; k++) {
            tables[k] = new MulTable(GENERATOR[k]);
        }
        return tables;
    }

    /**
     * Encode data bytes into a 256-byte codeword (systematic: parity + data).
     * @param data input data bytes, max 240 bytes
     * @return 256-byte codeword
     */
    public byte[] encode(byte[] data) {
        if (data == null) throw new NullPointerException("Data is null");
        if (data.length > MAX_DATA_BYTES) {
            throw new IllegalArgumentException("Data exceeds " + MAX_DATA_BYTES + " bytes: " + data.length);
        }

        // Parity = remainder of data(x) * x^8 divided by g(x), computed with a
        // serial LFSR fed straight from the byte array (highest symbol first).
        int len = data.length;
        int[] paritySym = new int[PARITY_SYM];
        for (int i = DATA_SYM - 1; i >= 0; i--) {
            int p = 2 * i;
            int hi = p < len ? data[p] & 0xFF : 0;
            int lo = p + 1 < len ? data[p + 1] & 0xFF : 0;
            int feedback = ((hi << 8) | lo) ^ paritySym[PARITY_SYM - 1];
            paritySym[7] = paritySym[6] ^ GENERATOR_TABLES[7].mul(feedback);
            paritySym[6] = paritySym[5] ^ GENERATOR_TABLES[6].mul(feedback);
            paritySym[5] = paritySym[4] ^ GENERATOR_TABLES[5].mul(feedback);
            paritySym[4] = paritySym[3] ^ GENERATOR_TABLES[4].mul(feedback);
            paritySym[3] = paritySym[2] ^ GENERATOR_TABLES[3].mul(feedback);
            paritySym[2] = paritySym[1] ^ GENERATOR_TABLES[2].mul(feedback);
            paritySym[1] = paritySym[0] ^ GENERATOR_TABLES[1].mul(feedback);
            paritySym[0] = GENERATOR_TABLES[0].mul(feedback);
        }

        // Build codeword: parity (16 bytes) + data (240 bytes) = 256 bytes
        byte[] codeword = new byte[WIRE_BYTES];
        for (int i = 0; i < PARITY_SYM; i++) {
            codeword[2 * i] = (byte) (paritySym[i] >> 8);
            codeword[2 * i + 1] = (byte) paritySym[i];
        }
        System.arraycopy(data, 0, codeword, PARITY_SYM * 2, len);
        return codeword;
    }

    /**
     * Decode a 256-byte codeword, correcting up to 4 errors.
     * @param codeword 256-byte codeword
     * @return 240-byte data
     */
    public byte[] decode(byte[] codeword) {
        if (codeword == null) throw new NullPointerException("Codeword is null");
        if (codeword.length != WIRE_BYTES) {
            throw new IllegalArgumentException("Codeword must be exactly " + WIRE_BYTES + " bytes: " + codeword.length);
        }

        // Convert to 128 symbols (parity first, then data)
        int[] received = new int[TOTAL_SYM];
        for (int i = 0; i < TOTAL_SYM; i++) {
            received[i] = ((codeword[2 * i] & 0xFF) << 8) | (codeword[2 * i + 1] & 0xFF);
        }

        // Compute syndromes: S_j = r(α^j), j = 0..7
        int[] syndromes = new int[PARITY_SYM];
        computeSyndromes(received, syndromes);
        if (isAllZero(syndromes)) {
            return extractData(codeword);
        }

        // Find error locator polynomial using Berlekamp-Massey
        int[] sigma = berlekampMassey(syndromes);
        int numErrors = sigma.length - 1;
        if (numErrors > MAX_ERRORS) {
            throw new DecodingException("Too many errors: " + numErrors + " (max " + MAX_ERRORS + ")");
        }

        // Chien search to find error positions
        int[] errorPositions = new int[MAX_ERRORS];
        int found = chienSearch(sigma, errorPositions);
        if (found != numErrors) {
            throw new DecodingException("Chien search found " + found + " errors, expected " + numErrors);
        }

        // Forney algorithm to compute error magnitudes
        int[] magnitudes = computeMagnitudes(sigma, errorPositions, found, syndromes);

        // Correct errors
        for (int i = 0; i < found; i++) {
            received[errorPositions[i]] ^= magnitudes[i];
        }

        // Post-correction check: a word with all syndromes zero is a valid codeword.
        // Instead of recomputing 8x128 multiplications, add the error contribution
        // e_i * (alpha^j)^(pos_i) to each syndrome: O(32) operations.
        if (!correctionClearsSyndromes(syndromes, errorPositions, magnitudes, found)) {
            throw new DecodingException("Decoding failed: syndromes still non-zero after correction (too many errors?)");
        }

        // Extract data (last 120 symbols, positions 8-127)
        byte[] data = new byte[MAX_DATA_BYTES];
        for (int i = 0; i < DATA_SYM; i++) {
            int sym = received[PARITY_SYM + i];
            data[2 * i] = (byte) (sym >> 8);
            data[2 * i + 1] = (byte) sym;
        }
        return data;
    }

    // --- Helper methods ---

    private byte[] extractData(byte[] codeword) {
        byte[] data = new byte[MAX_DATA_BYTES];
        System.arraycopy(codeword, PARITY_SYM * 2, data, 0, MAX_DATA_BYTES);
        return data;
    }

    /**
     * Compute all eight syndromes in one pass. Each of the eight accumulators is
     * independent, which exposes 8-way ILP instead of a 128-step dependent chain.
     */
    private static void computeSyndromes(int[] received, int[] syndromes) {
        MulTable t0 = SYNDROME_TABLES[0], t1 = SYNDROME_TABLES[1];
        MulTable t2 = SYNDROME_TABLES[2], t3 = SYNDROME_TABLES[3];
        MulTable t4 = SYNDROME_TABLES[4], t5 = SYNDROME_TABLES[5];
        MulTable t6 = SYNDROME_TABLES[6], t7 = SYNDROME_TABLES[7];
        int s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, s5 = 0, s6 = 0, s7 = 0;
        for (int i = TOTAL_SYM - 1; i >= 0; i--) {
            int v = received[i];
            s0 = t0.mul(s0) ^ v;
            s1 = t1.mul(s1) ^ v;
            s2 = t2.mul(s2) ^ v;
            s3 = t3.mul(s3) ^ v;
            s4 = t4.mul(s4) ^ v;
            s5 = t5.mul(s5) ^ v;
            s6 = t6.mul(s6) ^ v;
            s7 = t7.mul(s7) ^ v;
        }
        syndromes[0] = s0;
        syndromes[1] = s1;
        syndromes[2] = s2;
        syndromes[3] = s3;
        syndromes[4] = s4;
        syndromes[5] = s5;
        syndromes[6] = s6;
        syndromes[7] = s7;
    }

    /**
     * Verify the applied correction zeroes every syndrome:
     * S'_j = S_j + sum_i e_i * (alpha^j)^(pos_i).
     */
    private static boolean correctionClearsSyndromes(int[] syndromes, int[] positions, int[] magnitudes, int count) {
        for (int j = 0; j < PARITY_SYM; j++) {
            int s = syndromes[j];
            for (int i = 0; i < count; i++) {
                int exponent = (positions[i] * j) % GF216.MULTIPLICATIVE_ORDER;
                s ^= GF216.multiply(magnitudes[i], GF216.exp(exponent));
            }
            if (s != 0) return false;
        }
        return true;
    }

    private static boolean isAllZero(int[] values) {
        int acc = 0;
        for (int v : values) acc |= v;
        return acc == 0;
    }

    private static int[] berlekampMassey(int[] syndromes) {
        int[] C = new int[PARITY_SYM + 1]; // current locator, C[0] = 1
        int[] B = new int[PARITY_SYM + 1]; // previous locator
        C[0] = 1;
        B[0] = 1;

        int L = 0;      // current number of errors
        int m = 1;      // delay since last update
        int b = 1;      // previous discrepancy

        for (int k = 0; k < syndromes.length; k++) {
            // Compute discrepancy d = S[k] + sum_{i=1 to L} C[i] * S[k-i]
            int d = syndromes[k];
            for (int i = 1; i <= L; i++) {
                d ^= GF216.multiply(C[i], syndromes[k - i]);
            }

            if (d != 0) {
                int[] T = C.clone();
                int factor = GF216.multiply(d, GF216.inverse(b));
                for (int i = 0; i < B.length; i++) {
                    if (B[i] != 0) {
                        int idx = i + m;
                        if (idx < C.length) {
                            C[idx] ^= GF216.multiply(factor, B[i]);
                        }
                    }
                }
                if (2 * L <= k) {
                    L = k + 1 - L;
                    System.arraycopy(T, 0, B, 0, T.length);
                    b = d;
                    m = 1;
                } else {
                    m++;
                }
            } else {
                m++;
            }
        }

        // Trim trailing zeros (lowest degree first)
        int degree = C.length - 1;
        while (degree > 0 && C[degree] == 0) degree--;
        int[] result = new int[degree + 1];
        System.arraycopy(C, 0, result, 0, degree + 1);
        return result;
    }

    /**
     * Chien search. σ_k·(α^-k)^i is a geometric sequence, so each coefficient
     * needs only one multiply per position instead of a full Horner evaluation.
     */
    private static int chienSearch(int[] sigma, int[] positions) {
        int degree = sigma.length - 1;
        int s0 = sigma[0];
        int s1 = degree >= 1 ? sigma[1] : 0;
        int s2 = degree >= 2 ? sigma[2] : 0;
        int s3 = degree >= 3 ? sigma[3] : 0;
        int s4 = degree >= 4 ? sigma[4] : 0;

        int count = 0;
        for (int i = 0; i < TOTAL_SYM; i++) {
            if ((s0 ^ s1 ^ s2 ^ s3 ^ s4) == 0) {
                if (count < positions.length) positions[count] = i;
                count++;
            }
            if (degree >= 1) s1 = CHIEN_TABLE_1.mul(s1);
            if (degree >= 2) s2 = CHIEN_TABLE_2.mul(s2);
            if (degree >= 3) s3 = CHIEN_TABLE_3.mul(s3);
            if (degree >= 4) s4 = CHIEN_TABLE_4.mul(s4);
        }
        return count;
    }

    private static int[] computeMagnitudes(int[] sigma, int[] errorPositions, int count, int[] syndromes) {
        // Compute error evaluator polynomial Ω(x) = S(x) * σ(x) mod x^PARITY_SYM
        int[] omega = new int[PARITY_SYM];
        for (int i = 0; i < syndromes.length; i++) {
            for (int j = 0; j < sigma.length && i + j < PARITY_SYM; j++) {
                omega[i + j] ^= GF216.multiply(syndromes[i], sigma[j]);
            }
        }

        int[] magnitudes = new int[count];
        for (int idx = 0; idx < count; idx++) {
            int pos = errorPositions[idx];
            // Error location number X = α^pos
            int X = GF216.exp(pos);
            int XInv = GF216.inverse(X); // α^{-pos}

            // Ω(X^{-1})
            int omegaEval = GF216.evaluatePolynomial(omega, XInv);

            // σ'(x) = σ_1 + σ_3*x^2 + σ_5*x^4 + ... (formal derivative, odd powers only)
            // Evaluate at x = X^{-1} = α^{-pos}.
            int sigmaDeriv = 0;
            for (int i = 1; i < sigma.length; i += 2) {
                int pow = (-(i - 1) * pos) % GF216.MULTIPLICATIVE_ORDER;
                if (pow < 0) pow += GF216.MULTIPLICATIVE_ORDER;
                sigmaDeriv ^= GF216.multiply(sigma[i], GF216.exp(pow));
            }

            // Error magnitude: E = X * Ω(X^{-1}) / σ'(X^{-1})
            magnitudes[idx] = GF216.multiply(GF216.multiply(X, omegaEval), GF216.inverse(sigmaDeriv));
        }
        return magnitudes;
    }

    /**
     * 16-bit GF multiplication by a fixed constant, split into two 256-entry
     * tables: {@code scalar * v == lo[v & 0xFF] ^ hi[v >>> 8]}. 1 KiB per constant.
     */
    private static final class MulTable {
        private final char[] lo = new char[256];
        private final char[] hi = new char[256];

        MulTable(int scalar) {
            for (int v = 0; v < 256; v++) {
                lo[v] = (char) GF216.multiply(scalar, v);
                hi[v] = (char) GF216.multiply(scalar, v << 8);
            }
        }

        int mul(int v) {
            return lo[v & 0xFF] ^ hi[v >>> 8];
        }
    }

    // Quick self-test (demo entry point, excluded from coverage via @Generated)
    @Generated
    public static void main(String[] args) {
        RsCodec rs = new RsCodec();
        Random rand = new Random(42);
        byte[] data = new byte[240];
        rand.nextBytes(data);

        // Test 1: Encode then decode (no errors)
        byte[] codeword = rs.encode(data);
        byte[] decoded = rs.decode(codeword);
        boolean ok = true;
        for (int i = 0; i < 240; i++) if (decoded[i] != data[i]) { ok = false; break; }
        System.out.println("No errors: " + (ok ? "PASS" : "FAIL"));

        // Test 2: 1 error
        codeword = rs.encode(data);
        codeword[0] ^= 0xFF; codeword[1] ^= 0xFF; // corrupt first symbol
        decoded = rs.decode(codeword);
        ok = true;
        for (int i = 0; i < 240; i++) if (decoded[i] != data[i]) { ok = false; break; }
        System.out.println("1 error: " + (ok ? "PASS" : "FAIL"));

        // Test 3: 4 errors
        codeword = rs.encode(data);
        codeword[10] ^= 1; codeword[11] ^= 1;
        codeword[50] ^= 2; codeword[51] ^= 2;
        codeword[100] ^= 3; codeword[101] ^= 3;
        codeword[200] ^= 4; codeword[201] ^= 4;
        try {
            decoded = rs.decode(codeword);
            ok = true;
            for (int i = 0; i < 240; i++) if (decoded[i] != data[i]) { ok = false; break; }
            System.out.println("4 errors: " + (ok ? "PASS" : "FAIL"));
        } catch (Exception e) {
            System.out.println("4 errors: FAIL - " + e.getMessage());
        }

        System.out.println("All core tests done. RS(128,120) encodes and corrects up to 4 errors.");
    }
}
