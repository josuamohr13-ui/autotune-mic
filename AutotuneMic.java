import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;

/**
 * Autotune Mic - Live-Autotune fuer Discord & Co.
 *
 * Nimmt dein echtes Mikrofon auf, korrigiert die Tonhoehe live und gibt das Ergebnis
 * auf ein virtuelles Audiokabel (z.B. VB-Audio "CABLE Input") aus. In Discord waehlst
 * du dann "CABLE Output" (bzw. den umbenannten "Autotune Mic") als Mikrofon.
 *
 * Start:  Start-Autotune.bat   (oder: java AutotuneMic.java)
 * Test:   java AutotuneMic.java --selftest
 */
public class AutotuneMic {

    // ======================================================================
    // Musik-Grundlagen
    // ======================================================================
    static final String[] NOTES = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "H"};
    static final String[] SCALE_NAMES = {
            "Chromatisch (alle Toene)", "Dur", "Moll", "Harmonisch Moll",
            "Pentatonik Dur", "Pentatonik Moll", "Blues", "Ein Ton (Roboter)"};
    static final int[][] SCALES = {
            {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11},
            {0, 2, 4, 5, 7, 9, 11},
            {0, 2, 3, 5, 7, 8, 10},
            {0, 2, 3, 5, 7, 8, 11},
            {0, 2, 4, 7, 9},
            {0, 3, 5, 7, 10},
            {0, 3, 5, 6, 7, 10},
            {0}};

    // Harmonie-/Chorstimmen: Intervalle in Halbtoenen zur (gestimmten) Hauptstimme
    static final String[] HARM_NAMES = {
            "Aus", "Oktave hoch", "Quinte hoch", "Oktave + Quinte (Engel)", "Oktave tief",
            "Chor (Oktave hoch + tief)", "Dur-Akkord (Terz + Quinte)", "Moll-Akkord (Terz + Quinte)"};
    static final int[][] HARM = {{}, {12}, {7}, {12, 7}, {-12}, {12, -12}, {4, 7}, {3, 7}};

    static String noteName(int midi) {
        return NOTES[((midi % 12) + 12) % 12] + (Math.floorDiv(midi, 12) - 1);
    }

    // ======================================================================
    // Einstellungen (werden live von der Audio-Engine gelesen)
    // ======================================================================
    static class Settings {
        volatile int key = 0, scale = 0;
        volatile float retuneMs = 0, strength = 1f, offset = 0f, mix = 1f, soft = 0.5f;
        volatile float inGain = 1f, outGain = 1f, monGain = 1f, gateDb = -50f;
        volatile boolean bypass = false;
        volatile int mode = 0; // 0 = Normal, 1 = Ultra
        // Studio-Effekte, jeweils 0..1
        volatile float rev = 0f, echo = 0f, dbl = 0f, air = 0f, comp = 0f;
        // Stimme: Klangfarbe (Formant-Faktor, 1 = unveraendert) und Harmonie-/Chorstimmen
        volatile float formant = 1f, harmLvl = 0f;
        volatile int harm = 0;
        // Tonart-Erkennung: gesungene Zeit pro Tonklasse (C, C#, ... H)
        final float[] pcHist = new float[12];
        volatile boolean collecting = false;
    }

    /**
     * Tonart aus der Ton-Statistik bestimmen (Krumhansl-Profile, Korrelation fuer alle 24 Tonarten).
     * Rueckgabe: {grundton 0..11, skala (1 = Dur, 2 = Moll), sicherheit 0..100}
     */
    static int[] detectKey(float[] hist) {
        double[] maj = {6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88};
        double[] min = {6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17};
        // r[0..11] = Dur auf Grundton k, r[12..23] = Moll auf Grundton k
        double[] r = new double[24];
        for (int sc = 0; sc < 2; sc++) {
            double[] prof = sc == 0 ? maj : min;
            for (int k = 0; k < 12; k++) {
                double mx = 0, my = 0;
                for (int i = 0; i < 12; i++) { mx += hist[(i + k) % 12]; my += prof[i]; }
                mx /= 12; my /= 12;
                double sxy = 0, sxx = 0, syy = 0;
                for (int i = 0; i < 12; i++) {
                    double a = hist[(i + k) % 12] - mx, b = prof[i] - my;
                    sxy += a * b; sxx += a * a; syy += b * b;
                }
                r[sc * 12 + k] = sxx > 0 ? sxy / Math.sqrt(sxx * syy) : -1;
            }
        }
        int bi = 0;
        for (int i = 1; i < 24; i++) if (r[i] > r[bi]) bi = i;
        int bestKey = bi % 12, bestScale = bi < 12 ? 1 : 2;
        // Paralleltonart (z.B. C-Dur / A-Moll) hat dieselben Toene - zaehlt nicht als Konkurrenz
        int rel = bestScale == 1 ? 12 + (bestKey + 9) % 12 : (bestKey + 3) % 12;
        double best = r[bi], second = -1;
        for (int i = 0; i < 24; i++) if (i != bi && i != rel) second = Math.max(second, r[i]);
        int conf = (int) Math.round(Math.max(0, Math.min(1, (best - second) * 4 + (best - 0.5))) * 100);
        return new int[]{bestKey, bestScale, conf};
    }

    // ======================================================================
    // Presets
    // ======================================================================
    static class Preset {
        final String name;
        final boolean builtin;
        String cat = "Eigene";
        int key, scale, retune, strength, offset, mix, soft;   // key/scale = -1: deine Auswahl behalten
        int rev, echo, dbl, air, comp;                         // Effekte 0..100
        int formant = 100, harm = 0, harmLvl = 0;              // Klangfarbe in %, Harmonie-Art, Harmonie-Lautstaerke

        Preset(String name, int key, int scale, int retune, int strength, int offset, int mix, int soft, boolean builtin) {
            this.name = name; this.key = key; this.scale = scale; this.retune = retune;
            this.strength = strength; this.offset = offset; this.mix = mix; this.soft = soft; this.builtin = builtin;
        }

        /** Eingebaute Vorlage: Kategorie, Name, Autotune-Werte. Tonart bleibt die, die du eingestellt hast. */
        static Preset of(String cat, String name, int retune, int strength, int soft, int offset) {
            Preset p = new Preset(name, -1, -1, retune, strength, offset, 100, soft, true);
            p.cat = cat;
            return p;
        }

        /** Effekte setzen: Hall, Echo, Doppelung, Glanz, Kompressor (0..100). */
        Preset fx(int rev, int echo, int dbl, int air, int comp) {
            this.rev = rev; this.echo = echo; this.dbl = dbl; this.air = air; this.comp = comp;
            return this;
        }

        /** Stimme setzen: Klangfarbe in % (100 = deine), Harmonie-Art (Index in HARM_NAMES), Harmonie-Lautstaerke. */
        Preset voice(int formant, int harm, int harmLvl) {
            this.formant = formant; this.harm = harm; this.harmLvl = harmLvl;
            return this;
        }

        Preset scale(int scale) { this.scale = scale; return this; }

        Preset mix(int mix) { this.mix = mix; return this; }

        String encode() {
            return key + "," + scale + "," + retune + "," + strength + "," + offset + "," + mix + "," + soft
                    + "," + rev + "," + echo + "," + dbl + "," + air + "," + comp
                    + "," + formant + "," + harm + "," + harmLvl;
        }

        static Preset decode(String name, String s) {
            String[] p = s.split(",");
            int[] def = {0, 0, 0, 100, 0, 100, 50, 0, 0, 0, 0, 0, 100, 0, 0};
            int[] v = new int[def.length];
            for (int i = 0; i < v.length; i++) v[i] = i < p.length ? Integer.parseInt(p[i].trim()) : def[i];
            return new Preset(name, v[0], v[1], v[2], v[3], v[4], v[5], v[6], false)
                    .fx(v[7], v[8], v[9], v[10], v[11]).voice(v[12], v[13], v[14]);
        }

        @Override public String toString() { return "[" + cat + "]  " + name; }
    }

    static List<Preset> builtinPresets() {
        List<Preset> l = new ArrayList<>();
        //                     Kategorie  Name                          Geschw Staerke Weich Tonh.        Hall Echo Dopp Glanz Komp       Klangf. Harmonie Lautst.
        // --- Gesang: schoen, sauber, wie im Studio
        l.add(Preset.of("Gesang", "Studio-Gesang (sauber)",        40,  95, 65,  0).fx(20,  6, 12, 40, 45));
        l.add(Preset.of("Gesang", "Pop-Star",                      20, 100, 50,  0).fx(24, 10, 22, 55, 55));
        l.add(Preset.of("Gesang", "R&B Smooth",                    60,  90, 80,  0).fx(30, 14, 18, 35, 50).voice(97, 0, 0));
        l.add(Preset.of("Gesang", "Ballade / Emotional",           35,  95, 65,  0).fx(48, 26, 18, 45, 50));
        l.add(Preset.of("Gesang", "Indie / Sanft",                 90,  80, 85,  0).fx(25, 10, 10, 25, 35));
        l.add(Preset.of("Gesang", "Engelsgesang",                  30, 100, 60,  0).fx(70, 28, 30, 65, 45).voice(106, 3, 35));
        l.add(Preset.of("Gesang", "Himmlischer Chor",              35, 100, 65,  0).fx(72, 22, 45, 50, 45).voice(100, 5, 40));
        l.add(Preset.of("Gesang", "Harmonie (Dur)",                30, 100, 60,  0).fx(30, 12, 15, 45, 50).voice(100, 6, 35));
        l.add(Preset.of("Gesang", "Harmonie (Moll)",               30, 100, 60,  0).fx(30, 12, 15, 45, 50).voice(100, 7, 35));
        // --- Rap
        l.add(Preset.of("Rap",    "Melodic Rap",                   12, 100, 35,  0).fx(30, 20, 25, 50, 60));
        l.add(Preset.of("Rap",    "Cloud Rap (verhallt)",          15, 100, 40,  0).fx(60, 40, 30, 55, 55));
        l.add(Preset.of("Rap",    "Trap (hart)",                    0, 100, 15,  0).fx(16, 14, 12, 45, 60));
        l.add(Preset.of("Rap",    "Afro / Dancehall",              10, 100, 30,  0).fx(22, 25, 18, 55, 60));
        l.add(Preset.of("Rap",    "T-Pain (Roboter-Gesang)",        0, 100,  0,  0).fx(15, 10,  0, 45, 55));
        // --- Stimme veraendern (Tonhoehe + passende Klangfarbe = klingt echt, nicht nach Mickey Mouse)
        l.add(Preset.of("Stimme", "Tief & warm",                   45,  90, 70, -3).fx(20,  0, 10, 20, 55).voice(90, 0, 0));
        l.add(Preset.of("Stimme", "Sehr tief (Bass)",              45,  90, 70, -7).fx(22,  0, 10, 10, 60).voice(83, 0, 0));
        l.add(Preset.of("Stimme", "Hell & jung",                   40,  90, 70,  3).fx(22,  6, 10, 55, 50).voice(110, 0, 0));
        l.add(Preset.of("Stimme", "Hohe Stimme",                   40,  90, 70,  6).fx(25,  6, 10, 50, 50).voice(116, 0, 0));
        l.add(Preset.of("Stimme", "Kinderstimme",                  40,  85, 70,  8).fx(15,  0,  0, 45, 45).voice(125, 0, 0));
        l.add(Preset.of("Stimme", "Riese",                         40,  90, 60,-10).fx(35,  0,  0, 10, 60).voice(78, 0, 0));
        // --- Spass
        l.add(Preset.of("Spass",  "Daemon",                        20, 100, 40,-12).fx(55, 15,  0, 10, 55).voice(78, 0, 0));
        l.add(Preset.of("Spass",  "Roboter (ein Ton)",              0, 100,  0,  0).fx(10,  0,  0, 40, 50).scale(7));
        l.add(Preset.of("Spass",  "Chipmunk",                       0, 100, 30,  9).fx(10,  0,  0, 40, 40).voice(135, 0, 0));
        l.add(Preset.of("Spass",  "Alien",                         10, 100, 30,  5).fx(50, 30,  0, 50, 45).voice(120, 2, 60));
        // --- Basis
        l.add(Preset.of("Basis",  "Leichte Korrektur",            160,  55, 85,  0).fx(10,  0,  0, 20, 30));
        l.add(Preset.of("Basis",  "Aus (normale Stimme)",           0,   0, 50,  0).mix(0));
        return l;
    }

    // ======================================================================
    // DSP-Engine: Tonhoehen-Erkennung (YIN) + PSOLA-Pitch-Shifter
    //
    // PSOLA schneidet die Stimme in einzelne Schwingungsperioden und setzt sie
    // enger oder weiter wieder zusammen. Dadurch aendert sich nur die Tonhoehe,
    // die Klangfarbe (Formanten) deiner Stimme bleibt gleich - so wie bei
    // Gesangs-Autotune. Kein Mickey-Mouse- oder Roboter-Klang bei kleinen Korrekturen.
    // ======================================================================
    static class Engine {
        final int sr;
        final Settings s;

        // Anzeige-Werte (werden von der GUI gelesen)
        volatile float detectedMidi = -1, level = 0;
        volatile int targetMidi = -1;

        // Erkennung auf halbierter Abtastrate
        static final int HN = 1024, YW = 512;
        final float[] hist = new float[HN];
        final float[] yinBuf = new float[HN];
        int unvoiced = 1000;
        float lastDesired = 0;
        float smoothShift = 0f;
        float gateEnv = 0, envF = 0;

        // Glaettung der Tonverfolgung
        float trackMidi = -1;
        int jumpCount = 0;
        float jumpMidi = 0;
        int curTarget = -1;
        float prevTrack = -1, velS = 0;

        // PSOLA
        static final int RN = 1 << 15, RM = RN - 1;
        final float[] inR = new float[RN];          // Eingang (Ring, absolute Indizes)
        final float[] lpR = new float[RN];          // tiefpassgefilterter Eingang (fuer die Schnittpunkte)
        float lp1 = 0, lp2 = 0;
        final float lpCoef;
        static final int MN = 1024, MMASK = MN - 1;
        final long[] markPos = new long[MN];        // Analyse-Marken (eine pro Periode, auf der Schwingungsspitze)
        final int[] markP = new int[MN];            // Periode an der Marke (Fensterbreite)
        final float[] markPf = new float[MN];       // exakte Periode (fuer den Abstand -> genaue Tonhoehe)
        final float[] markRatio = new float[MN];    // gewuenschtes Tonhoehen-Verhaeltnis
        final boolean[] markVoiced = new boolean[MN];
        long markCount = 0;
        long N;                                     // Anzahl Eingangs-Samples
        final int pMax, pUnv, latency, markMargin;
        int curPeriod;
        float curPeriodF;
        float curRatio = 1f;
        boolean curVoiced = false;
        float limG = 1f;

        /** Eine Synthese-Stimme: die Hauptstimme oder eine Harmonie-/Chorstimme. */
        final class Voice {
            final float[] acc = new float[RN], wsum = new float[RN];
            double ts;
            long markCur = 0;

            Voice() { ts = N - latency - pMax; }
        }

        final Voice main;
        final Voice[] harm = new Voice[2];

        Engine(int sr, Settings s) {
            this.sr = sr;
            this.s = s;
            pMax = sr / 80;                              // tiefster Ton ~80 Hz
            pUnv = Math.round(sr * 0.005f);              // Pseudo-Periode fuer stimmlose Laute
            markMargin = (int) Math.ceil(1.6 * pMax);    // Platz fuer Klangfarben-Verschiebung
            latency = 4 * pMax;                          // ~50 ms bei 48 kHz
            lpCoef = 1f - (float) Math.exp(-2 * Math.PI * 900 / sr);
            curPeriod = pUnv;
            N = 4L * RN;                                 // Start mit "Stille-Vorgeschichte"
            addMark(N - markMargin - pUnv, pUnv, 1f, false);
            main = new Voice();
            harm[0] = new Voice();
            harm[1] = new Voice();
        }

        void addMark(long pos, int p, float r, boolean voiced) {
            int k = (int) (markCount & MMASK);
            markPos[k] = pos;
            markP[k] = p;
            markPf[k] = curVoiced && p == curPeriod ? curPeriodF : p;
            markRatio[k] = r;
            markVoiced[k] = voiced;
            markCount++;
        }

        /** Grains einer Stimme bis outEnd aufaddieren. */
        void synth(Voice v, long outEnd, double ratioMul, double formant, boolean onlyVoiced) {
            while (true) {
                long t = Math.round(v.ts);
                while (v.markCur + 1 < markCount
                        && Math.abs(markPos[(int) ((v.markCur + 1) & MMASK)] - t) <= Math.abs(markPos[(int) (v.markCur & MMASK)] - t)) {
                    v.markCur++;
                }
                if (markCount - v.markCur > MN - 8) v.markCur = markCount - MN + 8;
                int k = (int) (v.markCur & MMASK);
                int p = markP[k];
                if (t - p > outEnd - 1) break;
                boolean vo = markVoiced[k];
                double r = markRatio[k] * (vo ? ratioMul : 1.0);
                r = Math.max(0.4, Math.min(2.6, r));
                if (!onlyVoiced || vo) {
                    long mpos = markPos[k];
                    double ff = vo ? formant : 1.0;
                    float twoP = 2f * p;
                    for (int j = -p; j < p; j++) {
                        float wgt = 0.5f - 0.5f * (float) Math.cos(2 * Math.PI * (j + p) / twoP);
                        double src = mpos + j * ff;
                        long i0 = (long) Math.floor(src);
                        float fr = (float) (src - i0);
                        float a = inR[(int) (i0 & RM)], b = inR[(int) ((i0 + 1) & RM)];
                        int o = (int) ((t + j) & RM);
                        v.acc[o] += (a + (b - a) * fr) * wgt;
                        v.wsum[o] += wgt;
                    }
                }
                v.ts += Math.max(8.0, markPf[k] / r);
            }
        }

        static float take(Voice v, int o) {
            float ws = v.wsum[o];
            float y = ws > 1f ? v.acc[o] / ws : v.acc[o];
            v.acc[o] = 0f;
            v.wsum[o] = 0f;
            return y;
        }

        /** YIN-Grundfrequenz-Schaetzung; gibt 0 zurueck wenn keine klare Tonhoehe. */
        float yin(float[] x, int sr2) {
            int maxTau = Math.min(sr2 / 65, HN - YW - 2);
            int minTau = Math.max(2, sr2 / 1100);
            int start = HN - YW - maxTau - 1;
            float[] d = yinBuf;
            d[0] = 1f;
            double running = 0;
            for (int tau = 1; tau <= maxTau; tau++) {
                double sum = 0;
                int a = start, b = start + tau;
                for (int j = 0; j < YW; j++) {
                    float diff = x[a + j] - x[b + j];
                    sum += diff * diff;
                }
                running += sum;
                d[tau] = running > 0 ? (float) (sum * tau / running) : 1f;
            }
            int tau = -1;
            for (int t = minTau; t <= maxTau; t++) {
                if (d[t] < 0.15f) {
                    while (t + 1 <= maxTau && d[t + 1] < d[t]) t++;
                    tau = t;
                    break;
                }
            }
            if (tau < 0) return 0;
            float betterTau = tau;
            if (tau > 1 && tau < maxTau) {
                float a = d[tau - 1], b = d[tau], c = d[tau + 1];
                float denom = a - 2 * b + c;
                if (Math.abs(denom) > 1e-9f) betterTau = tau + 0.5f * (a - c) / denom;
            }
            return sr2 / betterTau;
        }

        boolean inScale(int n) {
            int[] sc = SCALES[Math.max(0, Math.min(SCALES.length - 1, s.scale))];
            int rel = (((n - s.key) % 12) + 12) % 12;
            for (int v : sc) if (v == rel) return true;
            return false;
        }

        int nearestInScale(float midi) {
            int center = Math.round(midi);
            int best = center;
            float bestDist = Float.MAX_VALUE;
            for (int n = center - 12; n <= center + 12; n++) {
                if (!inScale(n)) continue;
                float dist = Math.abs(n - midi);
                if (dist < bestDist) { bestDist = dist; best = n; }
            }
            return best;
        }

        /** Tonhoehe erkennen und gewuenschte Korrektur berechnen (einmal pro Block). */
        void analyse(float[] x, int n) {
            // ULTRA: Staerke, Geschwindigkeit und Weichheit werden automatisch gesetzt
            boolean ultra = s.mode == 1;
            float soft = ultra ? 0.1f : Math.max(0f, Math.min(1f, s.soft));
            double sum = 0;
            for (int i = 0; i < n; i++) sum += x[i] * x[i];
            float rms = (float) Math.sqrt(sum / n);
            level = rms;

            int m = n / 2;
            System.arraycopy(hist, m, hist, 0, HN - m);
            for (int k = 0; k < m; k++) hist[HN - m + k] = 0.5f * (x[2 * k] + x[2 * k + 1]);

            float db = (float) (20 * Math.log10(rms + 1e-9));
            boolean gateOpen = db > s.gateDb;
            float f = gateOpen ? yin(hist, sr / 2) : 0;

            float blockSec = (float) n / sr;
            int holdBlocks = Math.max(1, Math.round(0.15f / blockSec));
            float desired, tauMs;
            boolean voiced = false;

            if (f > 80 && f < 1100) {
                float midi = (float) (69 + 12 * Math.log(f / 440.0) / Math.log(2));
                if (trackMidi < 0 || unvoiced > holdBlocks) {
                    trackMidi = midi;
                    jumpCount = 0;
                } else if (Math.abs(midi - trackMidi) > 1.2f) {
                    // Ausreisser (Oktavfehler) erst nach 2 gleichen Messungen uebernehmen
                    if (jumpCount > 0 && Math.abs(midi - jumpMidi) < 0.8f) jumpCount++;
                    else { jumpCount = 1; jumpMidi = midi; }
                    if (jumpCount >= 2) { trackMidi = midi; jumpCount = 0; }
                } else {
                    jumpCount = 0;
                    trackMidi += (midi - trackMidi) * (ultra ? 0.95f : 0.85f - 0.45f * soft);
                }

                int cand = nearestInScale(trackMidi);
                float hyst = ultra ? 0.32f : 0.08f + 0.35f * soft;
                if (curTarget >= 0 && cand != curTarget && inScale(curTarget)
                        && Math.abs(trackMidi - curTarget) < Math.abs(trackMidi - cand) + hyst
                        && Math.abs(trackMidi - curTarget) < 1.5f) {
                    cand = curTarget;
                }
                curTarget = cand;

                // Gleitet die Stimme gerade von Ton zu Ton? Dann den Uebergang natuerlich lassen.
                float vel = prevTrack < 0 ? 0f : Math.abs(trackMidi - prevTrack) / blockSec;
                prevTrack = trackMidi;
                velS += (vel - velS) * 0.3f;
                boolean gliding = velS > 6f && Math.abs(trackMidi - cand) > 0.45f;

                // Tonart-Erkennung: gehaltene Toene nach Tonklasse aufsummieren (ungestimmt = Eingang)
                if (s.collecting && velS < 6f) {
                    int nr = Math.round(trackMidi);
                    if (Math.abs(trackMidi - nr) < 0.4f) s.pcHist[((nr % 12) + 12) % 12] += blockSec;
                }

                if (ultra) {
                    // gehaltene Toene praktisch perfekt, Uebergaenge weich
                    desired = (cand - trackMidi) * (gliding ? 0.6f : 1f);
                    tauMs = gliding ? 35f : 7f;
                } else {
                    desired = (cand - trackMidi) * s.strength;
                    tauMs = Math.max(s.retuneMs, 2f + 50f * soft);
                }
                detectedMidi = trackMidi;
                targetMidi = cand;
                lastDesired = desired;
                unvoiced = 0;

                // Periode fuer die Marken: aus der geglaetteten Tonhoehe (robust gegen Oktavfehler)
                float tf = (float) (440 * Math.pow(2, (trackMidi - 69) / 12.0));
                int p = Math.round(sr / tf);
                if (p >= sr / 1100 && p <= pMax) { curPeriod = p; curPeriodF = sr / tf; voiced = true; }
            } else {
                unvoiced++;
                if (unvoiced <= holdBlocks) {
                    desired = lastDesired;
                    tauMs = 30f;
                } else {
                    desired = 0;
                    tauMs = 150f;
                    detectedMidi = -1;
                    targetMidi = -1;
                    curTarget = -1;
                    trackMidi = -1;
                    prevTrack = -1;
                    velS = 0;
                }
            }

            float a = (float) (1 - Math.exp(-blockSec / (tauMs / 1000f)));
            smoothShift += (desired - smoothShift) * a;
            curVoiced = voiced;
            float r = (float) Math.pow(2, (smoothShift + s.offset) / 12.0);
            curRatio = s.bypass ? 1f : Math.max(0.45f, Math.min(2.2f, r));
            if (!voiced) curPeriod = pUnv;
        }

        /** Verarbeitet n Samples (n gerade) in-place. Werte im Bereich -1..1. Verzoegerung = latency. */
        void process(float[] x, int n) {
            float ig = s.inGain;
            for (int i = 0; i < n; i++) x[i] *= ig;
            analyse(x, n);

            // 1) Eingang (und tiefpassgefilterte Kopie) in den Ring schreiben
            for (int i = 0; i < n; i++) {
                int o = (int) ((N + i) & RM);
                inR[o] = x[i];
                lp1 += (x[i] - lp1) * lpCoef;
                lp2 += (lp1 - lp2) * lpCoef;
                lpR[o] = lp2;
            }
            N += n;

            // 2) neue Analyse-Marken: eine pro Periode, jeweils auf die Schwingungsspitze ausgerichtet
            //    (saubere Schnittpunkte = keine Rauheit / kein Verzerrer-Klang)
            long lastMark = markPos[(int) ((markCount - 1) & MMASK)];
            long limit = N - markMargin;
            while (true) {
                int P = curPeriod;
                long c = lastMark + P;
                int srch = curVoiced ? P / 4 : 0;
                if (c + srch > limit) break;
                long best = c;
                if (srch > 0) {
                    float bv = -Float.MAX_VALUE;
                    for (long q = c - srch; q <= c + srch; q++) {
                        float v = lpR[(int) (q & RM)];
                        if (v > bv) { bv = v; best = q; }
                    }
                }
                lastMark = best;
                addMark(best, P, curVoiced ? curRatio : 1f, curVoiced);
            }

            // 3) Grains aufaddieren: Hauptstimme + evtl. Harmoniestimmen
            long outEnd = N - latency;   // Ausgang [outEnd-n, outEnd) wird diesmal fertig
            double formant = s.bypass ? 1.0 : Math.max(0.7, Math.min(1.4, s.formant));
            synth(main, outEnd, 1.0, formant, false);
            int[] iv = HARM[Math.max(0, Math.min(HARM.length - 1, s.harm))];
            float hl = s.bypass ? 0f : s.harmLvl;
            for (int h = 0; h < 2; h++) {
                if (h < iv.length && hl > 0.001f) synth(harm[h], outEnd, Math.pow(2, iv[h] / 12.0), formant, true);
                else harm[h].ts = Math.max(harm[h].ts, main.ts); // mitlaufen lassen, damit sie sofort einsetzen kann
            }

            // 4) fertige Ausgangs-Samples ausgeben
            float og = s.outGain, mx = s.bypass ? 0f : s.mix;
            if (fx == null) fx = new Fx(sr, s);
            boolean fxOn = !s.bypass && (s.rev > 0.001f || s.echo > 0.001f || s.dbl > 0.001f || s.air > 0.001f || s.comp > 0.001f);
            // Rauschsperre auf dem verzoegerten Signal, damit Wortanfaenge nicht abgeschnitten werden
            float gateLin = (float) Math.pow(10, s.gateDb / 20.0) * 1.4f;
            float eA = 1f - (float) Math.exp(-1.0 / (0.001 * sr));
            float eR = 1f - (float) Math.exp(-1.0 / (0.050 * sr));
            float atk = 1f - (float) Math.exp(-1.0 / (0.004 * sr));
            float rel = 1f - (float) Math.exp(-1.0 / (0.120 * sr));
            long start = outEnd - n;
            float limRel = 1f - (float) Math.exp(-1.0 / (0.080 * sr));
            final float LIM = 0.89f; // -1 dBFS
            for (int i = 0; i < n; i++) {
                int o = (int) ((start + i) & RM);
                float wet = take(main, o);
                float hsum = take(harm[0], o) + take(harm[1], o);
                wet += hsum * hl * 0.7f;
                float dry = inR[o];   // gleicher Zeitpunkt wie das Autotune-Signal
                float ad = Math.abs(dry);
                envF += (ad - envF) * (ad > envF ? eA : eR);
                float gTarget = envF > gateLin ? 1f : 0f;
                gateEnv += (gTarget - gateEnv) * (gTarget > gateEnv ? atk : rel);
                float y = (dry * (1f - mx) + wet * mx) * gateEnv;
                if (fxOn) y = fx.process(y);
                y *= og;
                // sauberer Limiter statt Verzerrung: leiser regeln, nie zerren
                float ay = Math.abs(y);
                float need = ay > LIM ? LIM / ay : 1f;
                if (need < limG) limG = need;
                else limG += (need - limG) * limRel;
                y *= limG;
                x[i] = Math.max(-0.99f, Math.min(0.99f, y));
            }
        }

        Fx fx;
    }

    // ======================================================================
    // Studio-Effekte: Tiefen-Filter, Kompressor, Glanz-EQ, Doppelung, Echo, Hall
    // (das, was eine Autotune-Stimme in Songs so "fertig" klingen laesst)
    // ======================================================================
    static class Biquad {
        float b0 = 1, b1, b2, a1, a2, z1, z2;

        float process(float x) {
            float y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }

        void set(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = (float) (b0 / a0); this.b1 = (float) (b1 / a0); this.b2 = (float) (b2 / a0);
            this.a1 = (float) (a1 / a0); this.a2 = (float) (a2 / a0);
        }

        void highpass(int sr, double f, double q) {
            double w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
        }

        void lowpass(int sr, double f, double q) {
            double w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
        }

        void peak(int sr, double f, double q, double dB) {
            double A = Math.pow(10, dB / 40), w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            set(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
        }

        void highshelf(int sr, double f, double dB) {
            double A = Math.pow(10, dB / 40), w = 2 * Math.PI * f / sr, c = Math.cos(w), s = Math.sin(w);
            double al = s / 2 * Math.sqrt(2), sq = 2 * Math.sqrt(A) * al;
            set(A * ((A + 1) + (A - 1) * c + sq), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sq),
                    (A + 1) - (A - 1) * c + sq, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sq);
        }
    }

    static class Fx {
        final int sr;
        final Settings s;
        final Biquad hp = new Biquad(), pres = new Biquad(), shelf = new Biquad(), dblLp = new Biquad();
        float lastAir = -1;

        // Kompressor
        float env = 0, grSmooth = 1;
        final float cA, cR;

        // Doppelung (2 leicht verstimmte, verzoegerte Stimmen)
        static final int DN = 4096, DMK = DN - 1;
        final float[] dbuf = new float[DN];
        int dw = 0;
        double lfo1 = 0, lfo2 = 1.3;
        final double lfoInc1, lfoInc2;

        // Echo
        static final int EN = 1 << 16, EMK = EN - 1;
        final float[] ebuf = new float[EN];
        int ew = 0;
        final int echoLen;
        final Biquad echoLp = new Biquad(), echoHp = new Biquad();

        // Hall (Freeverb-artig: 6 Kammfilter + 3 Allpaesse)
        final float[][] comb;
        final int[] combIdx;
        final float[] combLp;
        final float[][] ap;
        final int[] apIdx;
        final Biquad revHp = new Biquad();
        final float[] pre;
        int preIdx = 0;

        Fx(int sr, Settings s) {
            this.sr = sr;
            this.s = s;
            hp.highpass(sr, 90, 0.707);
            pres.peak(sr, 3000, 1.0, 0);
            shelf.highshelf(sr, 7000, 0);
            cA = 1f - (float) Math.exp(-1.0 / (0.005 * sr));
            cR = 1f - (float) Math.exp(-1.0 / (0.150 * sr));
            lfoInc1 = 2 * Math.PI * 0.33 / sr;
            lfoInc2 = 2 * Math.PI * 0.21 / sr;
            echoLen = Math.round(sr * 0.34f);
            echoLp.lowpass(sr, 3200, 0.707);
            echoHp.highpass(sr, 250, 0.707);
            dblLp.lowpass(sr, 6000, 0.707);
            double k = sr / 44100.0;
            int[] ct = {1116, 1188, 1277, 1356, 1422, 1491};
            comb = new float[ct.length][];
            for (int i = 0; i < ct.length; i++) comb[i] = new float[(int) (ct[i] * k * 1.15)];
            combIdx = new int[ct.length];
            combLp = new float[ct.length];
            int[] at = {556, 441, 341};
            ap = new float[at.length][];
            for (int i = 0; i < at.length; i++) ap[i] = new float[(int) (at[i] * k)];
            apIdx = new int[at.length];
            revHp.highpass(sr, 300, 0.707);
            pre = new float[Math.round(sr * 0.025f)];
        }

        float process(float x) {
            float air = s.air, comp = s.comp, dbl = s.dbl, echo = s.echo, rev = s.rev;
            if (air != lastAir) {
                pres.peak(sr, 3000, 1.0, 2.5 * air);
                shelf.highshelf(sr, 7500, 7.0 * air);
                lastAir = air;
            }

            // Tiefen-Filter gegen Brummen/Poltern
            float y = hp.process(x);

            // Kompressor: gleichmaessige, "nahe" Stimme
            if (comp > 0.001f) {
                float a = Math.abs(y);
                env += (a - env) * (a > env ? cA : cR);
                float thrDb = -12f - 16f * comp;
                float ratio = 1f + 4f * comp;
                float lev = (float) (20 * Math.log10(env + 1e-9));
                float over = lev - thrDb;
                float grDb = over > 0 ? -over * (1f - 1f / ratio) : 0f;
                float makeup = -thrDb * (1f - 1f / ratio) * 0.35f;
                float g = (float) Math.pow(10, (grDb + makeup) / 20);
                grSmooth += (g - grSmooth) * 0.01f;
                y *= grSmooth;
            }

            // Glanz: Praesenz + Hoehen
            if (air > 0.001f) y = shelf.process(pres.process(y));

            // Doppelung
            dbuf[dw] = y;
            if (dbl > 0.001f) {
                lfo1 += lfoInc1;
                lfo2 += lfoInc2;
                float d1 = sr * (0.027f + 0.0012f * (float) Math.sin(lfo1));
                float d2 = sr * (0.039f + 0.0015f * (float) Math.sin(lfo2));
                float v = readFrac(dbuf, DMK, dw - d1) + readFrac(dbuf, DMK, dw - d2);
                y = y * (1f - 0.15f * dbl) + dblLp.process(v) * 0.24f * dbl;
            }
            dw = (dw + 1) & DMK;

            // Echo (gefiltert, damit es weich im Hintergrund bleibt)
            float eOut = ebuf[(ew - echoLen) & EMK];
            ebuf[ew] = echoHp.process(echoLp.process(y + eOut * 0.38f));
            ew = (ew + 1) & EMK;
            if (echo > 0.001f) y += eOut * 0.55f * echo;

            // Hall
            if (rev > 0.001f) {
                float in = revHp.process(pre[preIdx]) * 0.12f;
                pre[preIdx] = y;
                preIdx = (preIdx + 1) % pre.length;
                float sum = 0;
                for (int i = 0; i < comb.length; i++) {
                    float[] b = comb[i];
                    int idx = combIdx[i];
                    float o = b[idx];
                    combLp[i] = o * 0.72f + combLp[i] * 0.28f;
                    b[idx] = in + combLp[i] * 0.83f;
                    combIdx[i] = (idx + 1) % b.length;
                    sum += o;
                }
                for (int i = 0; i < ap.length; i++) {
                    float[] b = ap[i];
                    int idx = apIdx[i];
                    float bo = b[idx];
                    float o = -sum + bo;
                    b[idx] = sum + bo * 0.5f;
                    apIdx[i] = (idx + 1) % b.length;
                    sum = o;
                }
                y = y * (1f - 0.2f * rev) + sum * 0.9f * rev;
            }
            return y;
        }

        static float readFrac(float[] b, int mask, float pos) {
            int i0 = (int) Math.floor(pos);
            float fr = pos - i0;
            float a = b[i0 & mask], c = b[(i0 + 1) & mask];
            return a + (c - a) * fr;
        }
    }


    // ======================================================================
    // Audio-Ein-/Ausgabe
    // ======================================================================
    static final int BLOCK = 256;

    static class Audio {
        final Settings s;
        volatile Engine engine;
        volatile boolean running;
        volatile boolean monitorOn;
        Thread thread;
        TargetDataLine in;
        volatile SourceDataLine out, mon;
        Mixer.Info monInfo;
        int sr;

        Audio(Settings s) { this.s = s; }

        static boolean isPlayback(Mixer.Info mi) {
            return AudioSystem.getMixer(mi).isLineSupported(new Line.Info(SourceDataLine.class));
        }

        static boolean isCapture(Mixer.Info mi) {
            return AudioSystem.getMixer(mi).isLineSupported(new Line.Info(TargetDataLine.class));
        }

        @SuppressWarnings("unchecked")
        static <T extends DataLine> T openLine(Mixer.Info mi, Class<T> cls, float sr, int frames) throws Exception {
            Mixer m = AudioSystem.getMixer(mi);
            Exception last = null;
            for (int ch : new int[]{1, 2}) {
                AudioFormat f = new AudioFormat(sr, 16, ch, true, false);
                DataLine.Info info = new DataLine.Info(cls, f);
                if (!m.isLineSupported(info)) continue;
                try {
                    T line = (T) m.getLine(info);
                    if (line instanceof TargetDataLine tl) tl.open(f, frames * ch * 2);
                    else ((SourceDataLine) line).open(f, frames * ch * 2);
                    return line;
                } catch (Exception e) {
                    last = e;
                }
            }
            throw last != null ? last : new LineUnavailableException("Geraet unterstuetzt " + (int) sr + " Hz / 16 Bit nicht");
        }

        static SourceDataLine openPlayback(Mixer.Info mi, int sr) throws Exception {
            SourceDataLine l = openLine(mi, SourceDataLine.class, sr, BLOCK * 16);
            l.start();
            byte[] silence = new byte[BLOCK * l.getFormat().getChannels() * 2 * 3];
            l.write(silence, 0, silence.length);
            return l;
        }

        /** outInfo darf null sein (z.B. nur Test ohne virtuelles Kabel). */
        synchronized void start(Mixer.Info inInfo, Mixer.Info outInfo) throws Exception {
            Exception last = null;
            for (int rate : new int[]{48000, 44100}) {
                try {
                    in = openLine(inInfo, TargetDataLine.class, rate, BLOCK * 8);
                    out = outInfo != null ? openPlayback(outInfo, rate) : null;
                    sr = rate;
                    last = null;
                    break;
                } catch (Exception e) {
                    last = e;
                    closeLines();
                }
            }
            if (last != null) throw last;

            engine = new Engine(sr, s);
            running = true;
            in.start();
            thread = new Thread(this::loop, "autotune-audio");
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.setDaemon(true);
            thread.start();
        }

        /** Mithoeren an/aus bzw. auf anderes Geraet umschalten - geht auch waehrend es laeuft. */
        synchronized String setMonitor(Mixer.Info info, boolean on) {
            monitorOn = on;
            if (!running) return null;
            if (!on || info == null) { closeMon(); return null; }
            if (mon != null && info.equals(monInfo)) return null;
            closeMon();
            try {
                mon = openPlayback(info, sr);
                monInfo = info;
                return null;
            } catch (Exception e) {
                return e.getMessage();
            }
        }

        void closeMon() {
            SourceDataLine m = mon;
            mon = null;
            monInfo = null;
            if (m != null) {
                try { m.stop(); } catch (Exception ignored) { }
                try { m.close(); } catch (Exception ignored) { }
            }
        }

        void loop() {
            int inCh = in.getFormat().getChannels();
            byte[] ib = new byte[BLOCK * inCh * 2];
            byte[] ob = new byte[BLOCK * 2 * 2];
            byte[] mb = new byte[BLOCK * 2 * 2];
            float[] x = new float[BLOCK];
            float[] mx = new float[BLOCK];
            try {
                while (running) {
                    int got = 0;
                    while (got < ib.length && running) {
                        int r = in.read(ib, got, ib.length - got);
                        if (r <= 0) break;
                        got += r;
                    }
                    if (!running) break;
                    for (int i = 0; i < BLOCK; i++) {
                        if (inCh == 1) {
                            x[i] = (short) ((ib[2 * i] & 0xff) | (ib[2 * i + 1] << 8)) / 32768f;
                        } else {
                            int o = 4 * i;
                            float l = (short) ((ib[o] & 0xff) | (ib[o + 1] << 8)) / 32768f;
                            float rr = (short) ((ib[o + 2] & 0xff) | (ib[o + 3] << 8)) / 32768f;
                            x[i] = 0.5f * (l + rr);
                        }
                    }
                    engine.process(x, BLOCK);

                    SourceDataLine m = mon;
                    if (m != null && monitorOn) {
                        try {
                            float g = s.monGain;
                            for (int i = 0; i < BLOCK; i++) mx[i] = x[i] * g;
                            int ch = m.getFormat().getChannels();
                            pack(mx, mb, ch);
                            int len = BLOCK * ch * 2;
                            if (m.available() >= len) m.write(mb, 0, len);
                        } catch (Exception ignored) { }
                    }

                    SourceDataLine o = out;
                    if (o != null) {
                        int ch = o.getFormat().getChannels();
                        pack(x, ob, ch);
                        o.write(ob, 0, BLOCK * ch * 2);
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        static void pack(float[] x, byte[] b, int ch) {
            for (int i = 0; i < BLOCK; i++) {
                int v = Math.round(Math.max(-1f, Math.min(1f, x[i])) * 32767f);
                for (int c = 0; c < ch; c++) {
                    int o = (i * ch + c) * 2;
                    b[o] = (byte) v;
                    b[o + 1] = (byte) (v >> 8);
                }
            }
        }

        synchronized void stop() {
            running = false;
            if (in != null) { try { in.stop(); } catch (Exception ignored) { } }
            if (thread != null) {
                try { thread.join(500); } catch (InterruptedException ignored) { }
                thread = null;
            }
            closeLines();
            engine = null;
        }

        void closeLines() {
            closeMon();
            for (DataLine l : new DataLine[]{in, out}) {
                if (l != null) {
                    try { l.stop(); } catch (Exception ignored) { }
                    try { l.close(); } catch (Exception ignored) { }
                }
            }
            in = null;
            out = null;
        }
    }

    // ======================================================================
    // Oberflaeche
    // ======================================================================
    static final Path CONFIG = Paths.get(System.getProperty("user.home"), ".autotunemic.properties");
    static final Color ACCENT = new Color(168, 85, 247);
    static final Color BG = new Color(24, 24, 32);
    static final Color PANEL = new Color(34, 34, 46);
    static final Color FG = new Color(232, 232, 240);
    static final String NONE = "(keine)";

    final Settings settings = new Settings();
    final Audio audio = new Audio(settings);
    final Properties props = new Properties();

    // Anzeigename -> Geraet
    final Map<String, Mixer.Info> capMap = new LinkedHashMap<>(), playMap = new LinkedHashMap<>();

    JFrame frame;
    JComboBox<String> inBox, outBox, monBox;
    JCheckBox monCheck, bypassCheck;
    JButton startBtn, testBtn;
    JComboBox<Preset> presetBox;
    JComboBox<String> keyBox, scaleBox;
    SliderRow retune, strength, offset, mix, soft, inGain, outGain, monGain, gate;
    SliderRow revS, echoS, dblS, airS, compS, formS, harmLvlS;
    JComboBox<String> harmBox;
    PitchView pitchView;
    JToggleButton normalBtn, ultraBtn;
    JLabel modeInfo;
    JButton keyBtn, checkBtn;
    JCheckBox autoCheck;
    javax.swing.Timer keyTimer;
    boolean keyListening = false; // "Tonart erkennen" laeuft
    JLabel status;
    boolean loading = false;

    boolean live = false;     // "Start" gedrueckt (fuer Discord aktiv)
    boolean testing = false;  // "Test" gedrueckt (selbst hoeren)

    class SliderRow {
        final JSlider slider;
        final JLabel value;
        final java.util.function.IntFunction<String> fmt;

        SliderRow(JPanel p, GridBagConstraints c, String label, String tip, int min, int max, int val,
                  java.util.function.IntFunction<String> fmt, Runnable onChange) {
            this.fmt = fmt;
            JLabel l = new JLabel(label);
            l.setToolTipText(tip);
            slider = new JSlider(min, max, val);
            slider.setToolTipText(tip);
            slider.setOpaque(false);
            value = new JLabel(fmt.apply(val));
            value.setPreferredSize(new Dimension(80, 20));
            value.setForeground(ACCENT.brighter());
            slider.addChangeListener(e -> {
                value.setText(slider.isEnabled() ? fmt.apply(slider.getValue()) : "auto");
                onChange.run();
            });
            c.gridx = 0; c.weightx = 0; p.add(l, c);
            c.gridx = 1; c.weightx = 1; p.add(slider, c);
            c.gridx = 2; c.weightx = 0; p.add(value, c);
            c.gridy++;
        }

        int get() { return slider.getValue(); }
        void set(int v) { slider.setValue(v); value.setText(slider.isEnabled() ? fmt.apply(v) : "auto"); }
        void setEnabled(boolean b) {
            slider.setEnabled(b);
            value.setText(b ? fmt.apply(slider.getValue()) : "auto");
        }
    }

    /** Anzeige: erkannte Note, Zielnote, Abweichung und Pegel. */
    class PitchView extends JComponent {
        PitchView() { setPreferredSize(new Dimension(600, 110)); }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int W = getWidth(), H = getHeight();
            g.setColor(PANEL);
            g.fillRoundRect(0, 0, W, H, 16, 16);

            Engine e = audio.engine;
            float det = e != null ? e.detectedMidi : -1;
            int tgt = e != null ? e.targetMidi : -1;
            float lvl = e != null ? e.level : 0;

            g.setFont(new Font("Segoe UI", Font.BOLD, 34));
            String detTxt = det > 0 ? noteName(Math.round(det)) : "--";
            String tgtTxt = tgt > 0 ? noteName(tgt) : "--";
            g.setColor(new Color(160, 160, 180));
            g.drawString(detTxt, 20, 50);
            g.setColor(FG);
            g.drawString("→", 120, 50);
            g.setColor(ACCENT.brighter());
            g.drawString(tgtTxt, 170, 50);

            g.setFont(new Font("Segoe UI", Font.PLAIN, 12));
            g.setColor(new Color(150, 150, 170));
            g.drawString("deine Stimme", 20, 68);
            g.drawString("Autotune-Ziel", 170, 68);

            int bx = 290, bw = W - bx - 20, by = 24;
            g.setColor(new Color(50, 50, 66));
            g.fillRoundRect(bx, by, bw, 18, 9, 9);
            g.setColor(new Color(90, 90, 110));
            g.drawLine(bx + bw / 2, by - 4, bx + bw / 2, by + 22);
            if (det > 0 && tgt > 0) {
                float cents = Math.max(-50, Math.min(50, (det - tgt) * 100));
                int px = bx + bw / 2 + Math.round(cents / 50f * (bw / 2f - 6));
                Color c = Math.abs(cents) < 10 ? new Color(74, 222, 128) : Math.abs(cents) < 25 ? new Color(250, 204, 21) : new Color(248, 113, 113);
                g.setColor(c);
                g.fillOval(px - 7, by + 2, 14, 14);
                g.setColor(new Color(150, 150, 170));
                g.drawString(String.format("%+d Cent daneben", Math.round(cents)), bx, by + 36);
            } else {
                g.setColor(new Color(150, 150, 170));
                g.drawString(e == null ? "Gestoppt - druecke Start oder Test" : "Kein Ton erkannt (sing oder sprich etwas)", bx, by + 36);
            }

            int ly = H - 26;
            g.setColor(new Color(150, 150, 170));
            g.drawString("Pegel", 20, ly + 12);
            g.setColor(new Color(50, 50, 66));
            g.fillRoundRect(70, ly, W - 90, 14, 7, 7);
            float dB = (float) (20 * Math.log10(lvl + 1e-9));
            float frac = Math.max(0, Math.min(1, (dB + 70) / 70f));
            g.setColor(dB > settings.gateDb ? new Color(74, 222, 128) : new Color(100, 100, 120));
            g.fillRoundRect(70, ly, Math.round((W - 90) * frac), 14, 7, 7);
            float gf = Math.max(0, Math.min(1, (settings.gateDb + 70) / 70f));
            g.setColor(new Color(248, 113, 113));
            int gx = 70 + Math.round((W - 90) * gf);
            g.drawLine(gx, ly - 3, gx, ly + 17);
        }
    }

    static void setupLook() {
        try {
            UIManager.put("control", PANEL);
            UIManager.put("info", PANEL);
            UIManager.put("nimbusBase", new Color(30, 24, 48));
            UIManager.put("nimbusAlertYellow", new Color(248, 187, 0));
            UIManager.put("nimbusDisabledText", new Color(128, 128, 128));
            UIManager.put("nimbusFocus", ACCENT);
            UIManager.put("nimbusGreen", new Color(176, 179, 50));
            UIManager.put("nimbusInfoBlue", new Color(66, 139, 221));
            UIManager.put("nimbusLightBackground", BG);
            UIManager.put("nimbusOrange", ACCENT);
            UIManager.put("nimbusRed", new Color(169, 46, 34));
            UIManager.put("nimbusSelectedText", Color.WHITE);
            UIManager.put("nimbusSelectionBackground", ACCENT.darker());
            UIManager.put("text", FG);
            for (UIManager.LookAndFeelInfo i : UIManager.getInstalledLookAndFeels()) {
                if ("Nimbus".equals(i.getName())) { UIManager.setLookAndFeel(i.getClassName()); break; }
            }
        } catch (Exception ignored) { }
    }

    JPanel section(String title) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBackground(BG);
        TitledBorder tb = BorderFactory.createTitledBorder(BorderFactory.createLineBorder(new Color(60, 60, 80)), title);
        tb.setTitleColor(ACCENT.brighter());
        tb.setTitleFont(new Font("Segoe UI", Font.BOLD, 13));
        p.setBorder(BorderFactory.createCompoundBorder(tb, new EmptyBorder(4, 8, 6, 8)));
        p.setAlignmentX(0);
        return p;
    }

    static GridBagConstraints gbc() {
        GridBagConstraints c = new GridBagConstraints();
        c.gridy = 0;
        c.insets = new Insets(3, 4, 3, 4);
        c.fill = GridBagConstraints.HORIZONTAL;
        c.anchor = GridBagConstraints.WEST;
        return c;
    }

    static String displayName(Mixer.Info mi) {
        String n = mi.getName();
        if (n.startsWith("Prim") || n.toLowerCase().startsWith("primary")) return "Windows-Standard";
        return n;
    }

    void scanDevices() {
        capMap.clear();
        playMap.clear();
        for (Mixer.Info mi : AudioSystem.getMixerInfo()) {
            try {
                if (Audio.isCapture(mi)) capMap.putIfAbsent(displayName(mi), mi);
                if (Audio.isPlayback(mi)) playMap.putIfAbsent(displayName(mi), mi);
            } catch (Exception ignored) { }
        }
    }

    void fillDeviceBoxes() {
        loading = true;
        String curIn = inBox.getSelectedItem() != null ? (String) inBox.getSelectedItem() : props.getProperty("dev.in");
        String curOut = outBox.getSelectedItem() != null ? (String) outBox.getSelectedItem() : props.getProperty("dev.out");
        String curMon = monBox.getSelectedItem() != null ? (String) monBox.getSelectedItem() : props.getProperty("dev.mon");
        inBox.removeAllItems();
        outBox.removeAllItems();
        monBox.removeAllItems();
        for (String n : capMap.keySet()) if (!n.toLowerCase().contains("cable output")) inBox.addItem(n);
        for (String n : capMap.keySet()) if (n.toLowerCase().contains("cable output")) inBox.addItem(n);
        outBox.addItem(NONE);
        for (String n : playMap.keySet()) {
            outBox.addItem(n);
            if (!n.toLowerCase().contains("cable")) monBox.addItem(n);
        }
        select(inBox, curIn, null);
        select(outBox, curOut, "cable input");
        if (outBox.getSelectedIndex() <= 0) select(outBox, null, "voicemeeter input");
        select(monBox, curMon, null);
        loading = false;
    }

    static void select(JComboBox<String> b, String saved, String prefer) {
        if (saved != null)
            for (int i = 0; i < b.getItemCount(); i++)
                if (b.getItemAt(i).equals(saved)) { b.setSelectedIndex(i); return; }
        if (prefer != null)
            for (int i = 0; i < b.getItemCount(); i++)
                if (b.getItemAt(i).toLowerCase().contains(prefer)) { b.setSelectedIndex(i); return; }
        if (b.getItemCount() > 0 && b.getSelectedIndex() < 0) b.setSelectedIndex(0);
    }

    JComboBox<String> deviceBox() {
        JComboBox<String> b = new JComboBox<>();
        b.setPrototypeDisplayValue("CABLE Input (VB-Audio Virtual Cable) xx");
        b.setMaximumRowCount(14);
        return b;
    }

    void build() {
        loadProps();
        if (!"5".equals(props.getProperty("cfgVersion"))) {
            // Update: einmalig auf den natuerlichen Saenger-Klang umstellen
            Preset p = builtinPresets().get(0);
            if (p.key >= 0) props.setProperty("key", "" + p.key);
            if (p.scale >= 0) props.setProperty("scale", "" + p.scale);
            props.setProperty("formant", "" + p.formant);
            props.setProperty("harm", "" + p.harm);
            props.setProperty("harmLvl", "" + p.harmLvl);
            props.setProperty("retune", "" + p.retune);
            props.setProperty("strength", "" + p.strength);
            props.setProperty("offset", "" + p.offset);
            props.setProperty("mix", "" + p.mix);
            props.setProperty("soft", "" + p.soft);
            props.setProperty("rev", "" + p.rev);
            props.setProperty("echo", "" + p.echo);
            props.setProperty("dbl", "" + p.dbl);
            props.setProperty("air", "" + p.air);
            props.setProperty("comp", "" + p.comp);
            props.setProperty("preset", p.name);
            props.setProperty("cfgVersion", "5");
        }
        scanDevices();
        frame = new JFrame("Autotune Mic");
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosing(java.awt.event.WindowEvent e) { quit(); }
        });

        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBackground(BG);
        root.setBorder(new EmptyBorder(12, 14, 12, 14));

        // --- Kopf mit Start + Test
        JLabel title = new JLabel("Autotune Mic");
        title.setFont(new Font("Segoe UI", Font.BOLD, 26));
        title.setForeground(FG);
        JLabel sub = new JLabel("Live-Autotune fuer Discord, OBS, Spiele ...");
        sub.setForeground(new Color(150, 150, 170));
        JPanel head = new JPanel(new BorderLayout(8, 0));
        head.setOpaque(false);
        JPanel ht = new JPanel(new GridLayout(2, 1));
        ht.setOpaque(false);
        ht.add(title);
        ht.add(sub);
        head.add(ht, BorderLayout.CENTER);
        startBtn = new JButton();
        startBtn.setFont(new Font("Segoe UI Symbol", Font.BOLD, 15));
        startBtn.setPreferredSize(new Dimension(150, 44));
        startBtn.setToolTipText("Autotune fuer Discord einschalten (Ausgabe aufs virtuelle Mikro)");
        startBtn.addActionListener(e -> { live = !live; sync(); });
        testBtn = new JButton();
        testBtn.setFont(new Font("Segoe UI Symbol", Font.BOLD, 15));
        testBtn.setPreferredSize(new Dimension(150, 44));
        testBtn.setToolTipText("Hoer dir selbst mit Autotune zu - am besten mit Kopfhoerern");
        testBtn.addActionListener(e -> { testing = !testing; sync(); });
        JPanel hb = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        hb.setOpaque(false);
        hb.add(testBtn);
        hb.add(startBtn);
        head.add(hb, BorderLayout.EAST);
        head.setAlignmentX(0);
        root.add(head);
        root.add(Box.createVerticalStrut(10));

        // --- Modus: Normal / Ultra
        JPanel md = section("Modus");
        GridBagConstraints mc = gbc();
        normalBtn = new JToggleButton("Normal");
        ultraBtn = new JToggleButton("★ ULTRA");
        for (JToggleButton b : List.of(normalBtn, ultraBtn)) {
            b.setFont(new Font("Segoe UI Symbol", Font.BOLD, 15));
            b.setPreferredSize(new Dimension(150, 38));
        }
        normalBtn.setToolTipText("Autotune hoerbar, aber nicht uebertrieben - du stellst alles mit den Reglern ein");
        ultraBtn.setToolTipText("Jeder gehaltene Ton wird praktisch perfekt getroffen, Uebergaenge bleiben natuerlich");
        ButtonGroup bg = new ButtonGroup();
        bg.add(normalBtn);
        bg.add(ultraBtn);
        normalBtn.addActionListener(e -> setMode(0));
        ultraBtn.addActionListener(e -> setMode(1));
        JPanel mb = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        mb.setOpaque(false);
        mb.add(normalBtn);
        mb.add(ultraBtn);
        modeInfo = new JLabel(" ");
        modeInfo.setForeground(new Color(180, 180, 200));
        mc.gridx = 0; mc.weightx = 0; md.add(mb, mc);
        mc.gridx = 1; mc.weightx = 1; md.add(modeInfo, mc);
        root.add(md);
        root.add(Box.createVerticalStrut(8));

        // --- Geraete
        JPanel dev = section("Geraete");
        GridBagConstraints c = gbc();
        inBox = deviceBox();
        outBox = deviceBox();
        monBox = deviceBox();
        fillDeviceBoxes();
        inBox.addActionListener(e -> { if (!loading) { saveProps(); restartIfRunning(); } });
        outBox.addActionListener(e -> { if (!loading) { saveProps(); restartIfRunning(); } });
        monBox.addActionListener(e -> { if (!loading) { saveProps(); applyMonitor(); } });
        JButton refresh = new JButton("↻");
        refresh.setToolTipText("Geraeteliste neu laden (z.B. nach Anstecken eines Headsets)");
        refresh.addActionListener(e -> { scanDevices(); fillDeviceBoxes(); });

        c.gridx = 0; dev.add(new JLabel("Mikrofon:"), c);
        c.gridx = 1; c.weightx = 1; dev.add(inBox, c); c.weightx = 0;
        c.gridx = 2; dev.add(refresh, c); c.gridy++;
        c.gridx = 0; dev.add(new JLabel("Discord-Mikro (Ausgabe):"), c);
        c.gridx = 1; c.weightx = 1; c.gridwidth = 2; dev.add(outBox, c); c.gridwidth = 1; c.weightx = 0; c.gridy++;
        c.gridx = 0; dev.add(new JLabel("Lautsprecher / Kopfhoerer:"), c);
        c.gridx = 1; c.weightx = 1; c.gridwidth = 2; dev.add(monBox, c); c.gridwidth = 1; c.weightx = 0; c.gridy++;
        monCheck = new JCheckBox("Mithoeren: mich selbst hoeren, auch waehrend ich in Discord bin");
        monCheck.setOpaque(false);
        monCheck.setSelected(Boolean.parseBoolean(props.getProperty("dev.monOn", "false")));
        monCheck.addActionListener(e -> { saveProps(); applyMonitor(); updateButtons(); });
        c.gridx = 0; c.gridwidth = 3; dev.add(monCheck, c); c.gridwidth = 1; c.gridy++;
        autoCheck = new JCheckBox("Beim Oeffnen automatisch fuer Discord/Spiele starten");
        autoCheck.setOpaque(false);
        autoCheck.setSelected(Boolean.parseBoolean(props.getProperty("autostart", "false")));
        autoCheck.addActionListener(e -> saveProps());
        c.gridx = 0; c.gridwidth = 3; dev.add(autoCheck, c); c.gridwidth = 1; c.gridy++;
        checkBtn = new JButton("\u2714  Virtuelles Mikro pruefen");
        checkBtn.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 12));
        checkBtn.setToolTipText("Schickt einen kurzen Testton durch das virtuelle Kabel und prueft, ob er am Mikro ankommt");
        checkBtn.addActionListener(e -> checkCable());
        JButton sndBtn = new JButton("Windows-Sound-Einstellungen");
        sndBtn.setToolTipText("Oeffnet die Aufnahmegeraete von Windows (z.B. um CABLE Output in \"Autotune Mic\" umzubenennen)");
        sndBtn.addActionListener(e -> {
            try { new ProcessBuilder("control", "mmsys.cpl,,1").start(); }
            catch (Exception ex) { status.setText("Konnte die Sound-Einstellungen nicht oeffnen: " + ex.getMessage()); }
        });
        JPanel cb = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        cb.setOpaque(false);
        cb.add(checkBtn);
        cb.add(sndBtn);
        c.gridx = 0; c.gridwidth = 3; dev.add(cb, c); c.gridwidth = 1; c.gridy++;
        JLabel micHint = new JLabel("<html><div style='width:520px'>In Discord, OBS, Minecraft (Simple Voice Chat) usw. als Mikrofon "
                + "<b>CABLE Output (VB-Audio Virtual Cable)</b> waehlen. Das Programm muss dabei laufen (Start).</div></html>");
        micHint.setForeground(new Color(150, 150, 170));
        c.gridx = 0; c.gridwidth = 3; dev.add(micHint, c); c.gridwidth = 1; c.gridy++;
        root.add(dev);
        root.add(Box.createVerticalStrut(8));

        // --- Anzeige
        pitchView = new PitchView();
        pitchView.setAlignmentX(0);
        root.add(pitchView);
        root.add(Box.createVerticalStrut(8));

        // --- Preset & Tonart
        JPanel pp = section("Preset & Tonart");
        c = gbc();
        presetBox = new JComboBox<>();
        presetBox.setMaximumRowCount(16);
        reloadPresetBox(null);
        presetBox.addActionListener(e -> {
            if (loading) return;
            Preset p = (Preset) presetBox.getSelectedItem();
            if (p != null) applyPreset(p);
        });
        JButton save = new JButton("Speichern ...");
        save.setToolTipText("Aktuelle Regler als eigenes Preset speichern");
        save.addActionListener(e -> savePreset());
        JButton del = new JButton("Loeschen");
        del.setToolTipText("Eigenes Preset loeschen");
        del.addActionListener(e -> deletePreset());
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        btns.setOpaque(false);
        btns.add(save);
        btns.add(del);
        c.gridx = 0; pp.add(new JLabel("Preset:"), c);
        c.gridx = 1; c.weightx = 1; pp.add(presetBox, c); c.weightx = 0;
        c.gridx = 2; pp.add(btns, c); c.gridy++;

        keyBox = new JComboBox<>(NOTES);
        scaleBox = new JComboBox<>(SCALE_NAMES);
        keyBox.addActionListener(e -> { settings.key = keyBox.getSelectedIndex(); changed(); });
        scaleBox.addActionListener(e -> { settings.scale = scaleBox.getSelectedIndex(); changed(); });
        JPanel ks = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        ks.setOpaque(false);
        ks.add(keyBox);
        ks.add(scaleBox);
        keyBtn = new JButton("\u266B  Tonart erkennen");
        keyBtn.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 12));
        keyBtn.setToolTipText("Sing oder summ ca. 15 Sekunden deine Melodie - das Programm stellt die Tonart automatisch ein");
        keyBtn.addActionListener(e -> toggleKeyDetect());
        ks.add(keyBtn);
        c.gridx = 0; pp.add(new JLabel("Tonart:"), c);
        c.gridx = 1; c.gridwidth = 2; pp.add(ks, c); c.gridwidth = 1; c.gridy++;
        root.add(pp);
        root.add(Box.createVerticalStrut(8));

        // --- Autotune-Regler
        JPanel at = section("Autotune");
        c = gbc();
        retune = new SliderRow(at, c, "Geschwindigkeit", "Wie schnell auf den richtigen Ton gezogen wird. 0 ms = harter T-Pain-Effekt, hoeher = natuerlicher",
                0, 400, 0, v -> v == 0 ? "sofort" : v + " ms", () -> { settings.retuneMs = retune.get(); changed(); });
        soft = new SliderRow(at, c, "Weichheit", "Hoeher = weichere, fluessigere Uebergaenge und weniger Springen zwischen Toenen",
                0, 100, 50, v -> v + " %", () -> { settings.soft = soft.get() / 100f; changed(); });
        strength = new SliderRow(at, c, "Staerke", "Wie stark korrigiert wird",
                0, 100, 100, v -> v + " %", () -> { settings.strength = strength.get() / 100f; changed(); });
        offset = new SliderRow(at, c, "Tonhoehe", "Stimme hoeher (Chipmunk) oder tiefer (Monster) machen, in Halbtoenen",
                -12, 12, 0, v -> (v > 0 ? "+" : "") + v + " HT", () -> { settings.offset = offset.get(); changed(); });
        mix = new SliderRow(at, c, "Mix", "Anteil des Autotune-Signals (100 % = nur Autotune)",
                0, 100, 100, v -> v + " %", () -> { settings.mix = mix.get() / 100f; changed(); });
        root.add(at);
        root.add(Box.createVerticalStrut(8));

        // --- Studio-Effekte
        JPanel fxp = section("Studio-Effekte (Song-Sound)");
        c = gbc();
        java.util.function.IntFunction<String> pct = v -> v == 0 ? "aus" : v + " %";
        revS = new SliderRow(fxp, c, "Hall", "Raumklang wie im Studio-Song", 0, 100, 0, pct, () -> { settings.rev = revS.get() / 100f; changed(); });
        echoS = new SliderRow(fxp, c, "Echo", "Leises Echo hinter der Stimme", 0, 100, 0, pct, () -> { settings.echo = echoS.get() / 100f; changed(); });
        dblS = new SliderRow(fxp, c, "Doppelung", "Macht die Stimme voller, als wuerdest du doppelt singen", 0, 100, 0, pct, () -> { settings.dbl = dblS.get() / 100f; changed(); });
        airS = new SliderRow(fxp, c, "Glanz", "Klarere, hellere Stimme (Praesenz und Hoehen)", 0, 100, 0, pct, () -> { settings.air = airS.get() / 100f; changed(); });
        compS = new SliderRow(fxp, c, "Kompressor", "Gleichmaessige Lautstaerke, Stimme klingt naeher und dichter", 0, 100, 0, pct, () -> { settings.comp = compS.get() / 100f; changed(); });
        root.add(fxp);
        root.add(Box.createVerticalStrut(8));

        // --- Stimme: Klangfarbe + Harmonien
        JPanel vp = section("Stimme & Chor");
        c = gbc();
        formS = new SliderRow(vp, c, "Klangfarbe", "Dunkler (tiefe, grosse Stimme) oder heller (junge, hohe Stimme) - unabhaengig von der Tonhoehe",
                70, 140, 100, v -> v == 100 ? "deine" : v < 100 ? "dunkler " + (100 - v) + " %" : "heller " + (v - 100) + " %",
                () -> { settings.formant = formS.get() / 100f; changed(); });
        harmBox = new JComboBox<>(HARM_NAMES);
        harmBox.addActionListener(e -> { settings.harm = harmBox.getSelectedIndex(); changed(); });
        c.gridx = 0; c.weightx = 0; vp.add(new JLabel("Harmonie / Chor"), c);
        c.gridx = 1; c.weightx = 1; c.gridwidth = 2; vp.add(harmBox, c); c.gridwidth = 1; c.weightx = 0; c.gridy++;
        harmLvlS = new SliderRow(vp, c, "Harmonie-Lautst.", "Wie laut die zusaetzlichen Chorstimmen sind",
                0, 100, 0, v -> v == 0 ? "aus" : v + " %", () -> { settings.harmLvl = harmLvlS.get() / 100f; changed(); });
        root.add(vp);
        root.add(Box.createVerticalStrut(8));

        // --- Pegel
        JPanel lv = section("Lautstaerke & Rauschsperre");
        c = gbc();
        inGain = new SliderRow(lv, c, "Mikrofon", "Verstaerkung deines Mikrofons",
                0, 400, 100, v -> v + " %", () -> { settings.inGain = inGain.get() / 100f; saveProps(); });
        outGain = new SliderRow(lv, c, "Discord-Mikro", "Lautstaerke des Autotune-Mikros in Discord",
                0, 300, 100, v -> v + " %", () -> { settings.outGain = outGain.get() / 100f; saveProps(); });
        monGain = new SliderRow(lv, c, "Mithoeren", "Wie laut du dich selbst hoerst (Test / Mithoeren)",
                0, 200, 80, v -> v + " %", () -> { settings.monGain = monGain.get() / 100f; saveProps(); });
        gate = new SliderRow(lv, c, "Rauschsperre", "Alles leiser als dieser Wert wird stumm geschaltet (rote Linie im Pegel)",
                -80, -20, -50, v -> v + " dB", () -> { settings.gateDb = gate.get(); saveProps(); });
        bypassCheck = new JCheckBox("Autotune kurz aus (Bypass)");
        bypassCheck.setOpaque(false);
        bypassCheck.addActionListener(e -> settings.bypass = bypassCheck.isSelected());
        c.gridx = 0; c.gridwidth = 3; lv.add(bypassCheck, c); c.gridwidth = 1; c.gridy++;
        root.add(lv);
        root.add(Box.createVerticalStrut(8));

        status = new JLabel(" ");
        status.setForeground(new Color(180, 180, 200));
        status.setAlignmentX(0);
        root.add(status);

        // gespeicherte Werte laden
        loading = true;
        keyBox.setSelectedIndex(intProp("key", 0));
        scaleBox.setSelectedIndex(intProp("scale", 0));
        retune.set(intProp("retune", 0));
        soft.set(intProp("soft", 50));
        strength.set(intProp("strength", 100));
        offset.set(intProp("offset", 0));
        mix.set(intProp("mix", 100));
        inGain.set(intProp("inGain", 100));
        outGain.set(intProp("outGain", 100));
        monGain.set(intProp("monGain", 80));
        gate.set(intProp("gate", -50));
        setModeUi(intProp("mode", 0));
        revS.set(intProp("rev", 0));
        echoS.set(intProp("echo", 0));
        dblS.set(intProp("dbl", 0));
        airS.set(intProp("air", 0));
        compS.set(intProp("comp", 0));
        formS.set(intProp("formant", 100));
        harmBox.setSelectedIndex(Math.max(0, Math.min(HARM_NAMES.length - 1, intProp("harm", 0))));
        harmLvlS.set(intProp("harmLvl", 0));
        String pname = props.getProperty("preset");
        for (int i = 0; i < presetBox.getItemCount(); i++)
            if (presetBox.getItemAt(i).name.equals(pname)) presetBox.setSelectedIndex(i);
        loading = false;
        pushAll();
        updateButtons();

        if (outBox.getSelectedIndex() <= 0) {
            status.setText("<html><font color='#facc15'>Kein virtuelles Kabel gefunden!</font> Installiere VB-Audio Virtual Cable "
                    + "(siehe ANLEITUNG.txt). \"Test\" funktioniert trotzdem.</html>");
        } else if (!((String) outBox.getSelectedItem()).toLowerCase().contains("cable")
                && !((String) outBox.getSelectedItem()).toLowerCase().contains("voicemeeter")
                && (hasCable(outBox, "cable input") || hasCable(outBox, "voicemeeter"))) {
            status.setText("<html><font color='#facc15'><b>Achtung:</b> \"Discord-Mikro (Ausgabe)\" steht auf \"" + outBox.getSelectedItem()
                    + "\".</font> Stell dort <b>CABLE Input</b> ein, sonst kommt in Discord/Spielen nichts an.</html>");
        } else {
            status.setText("Bereit. \"Test\" = dich selbst hoeren.  \"Start\" = Autotune fuer Discord einschalten.");
        }

        JScrollPane sp = new JScrollPane(root);
        sp.setBorder(null);
        sp.getVerticalScrollBar().setUnitIncrement(16);
        frame.setContentPane(sp);
        frame.pack();
        Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
        frame.setSize(Math.max(660, frame.getWidth() + 20), Math.min(frame.getHeight() + 10, scr.height - 60));
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);

        new javax.swing.Timer(40, e -> pitchView.repaint()).start();
        if (autoCheck.isSelected()) SwingUtilities.invokeLater(() -> { live = true; sync(); });
    }

    static boolean hasCable(JComboBox<String> b, String needle) {
        for (int i = 0; i < b.getItemCount(); i++) if (b.getItemAt(i).toLowerCase().contains(needle)) return true;
        return false;
    }

    Mixer.Info inInfo() { return capMap.get((String) inBox.getSelectedItem()); }
    Mixer.Info outInfo() { Object o = outBox.getSelectedItem(); return o == null || NONE.equals(o) ? null : playMap.get((String) o); }
    Mixer.Info monInfo() { Object o = monBox.getSelectedItem(); return o == null ? null : playMap.get((String) o); }

    /** Audio passend zu live/testing starten oder stoppen. */
    void sync() {
        boolean want = live || testing || keyListening;
        if (want && !audio.running) {
            Mixer.Info in = inInfo();
            Mixer.Info out = outInfo();
            if (in == null) {
                fail("Bitte ein Mikrofon auswaehlen.");
                return;
            }
            if (((String) inBox.getSelectedItem()).toLowerCase().contains("cable")) {
                fail("Als Mikrofon bitte dein echtes Mikro waehlen, nicht das virtuelle Kabel!");
                return;
            }
            if (live && out == null) {
                fail("Fuer Discord bitte bei \"Discord-Mikro (Ausgabe)\" CABLE Input waehlen.");
                return;
            }
            try {
                audio.start(in, out);
            } catch (Exception ex) {
                audio.stop();
                fail("Fehler beim Starten: " + ex.getMessage());
                return;
            }
        } else if (!want && audio.running) {
            audio.stop();
        }
        applyMonitor();
        updateButtons();
    }

    void fail(String msg) {
        stopKeyUi();
        live = false;
        testing = false;
        if (audio.running) audio.stop();
        updateButtons();
        status.setText("<html><font color='#f87171'>" + msg + "</font></html>");
    }

    // ---------------- Virtuelles Mikro pruefen ----------------
    /** Zum Wiedergabe-Ende des Kabels (z.B. "CABLE Input") das passende Aufnahme-Ende ("CABLE Output") suchen. */
    Mixer.Info cableCapture(String outName) {
        String lower = outName.toLowerCase();
        int cut = lower.indexOf(" (");
        String base = (cut > 0 ? lower.substring(0, cut) : lower).replace("input", "output");
        for (Map.Entry<String, Mixer.Info> en : capMap.entrySet())
            if (en.getKey().toLowerCase().startsWith(base)) return en.getValue();
        return null;
    }

    void checkCable() {
        Mixer.Info out = outInfo();
        String outName = (String) outBox.getSelectedItem();
        if (out == null || outName == null || !(outName.toLowerCase().contains("cable") || outName.toLowerCase().contains("voicemeeter"))) {
            status.setText("<html><font color='#f87171'>Bei \"Discord-Mikro (Ausgabe)\" ist kein virtuelles Kabel gewaehlt.</font> "
                    + "Stell dort <b>CABLE Input</b> ein und pruefe nochmal.</html>");
            return;
        }
        Mixer.Info cap = cableCapture(outName);
        if (cap == null) {
            status.setText("<html><font color='#f87171'>Das Aufnahme-Ende des Kabels (CABLE Output) wurde nicht gefunden.</font> "
                    + "Ist es in den Windows-Sound-Einstellungen deaktiviert?</html>");
            return;
        }
        boolean wasRunning = audio.running;
        if (wasRunning) audio.stop();
        checkBtn.setEnabled(false);
        status.setText("Pruefe virtuelles Mikro ... (kurzer Testton)");
        new Thread(() -> {
            String result = cableTest(out, cap);
            SwingUtilities.invokeLater(() -> {
                checkBtn.setEnabled(true);
                if (wasRunning) sync();
                status.setText(result);
            });
        }, "kabel-test").start();
    }

    /** Spielt 1,2 s Testton ins Kabel und misst, ob er am Aufnahme-Ende ankommt. */
    static String cableTest(Mixer.Info out, Mixer.Info cap) {
        SourceDataLine o = null;
        TargetDataLine r = null;
        try {
            int sr = 48000;
            o = Audio.openLine(out, SourceDataLine.class, sr, 4096);
            r = Audio.openLine(cap, TargetDataLine.class, sr, 8192);
            int och = o.getFormat().getChannels(), rch = r.getFormat().getChannels();
            r.start();
            o.start();
            final SourceDataLine oo = o;
            Thread play = new Thread(() -> {
                byte[] b = new byte[512 * och * 2];
                float[] x = new float[512];
                for (int blk = 0, pos = 0; blk < sr * 12 / 10 / 512; blk++) {
                    for (int i = 0; i < 512; i++, pos++) x[i] = (float) (0.2 * Math.sin(2 * Math.PI * 1000 * pos / sr));
                    for (int i = 0; i < 512; i++) {
                        int v = Math.round(x[i] * 32767);
                        for (int ch = 0; ch < och; ch++) { b[(i * och + ch) * 2] = (byte) v; b[(i * och + ch) * 2 + 1] = (byte) (v >> 8); }
                    }
                    oo.write(b, 0, b.length);
                }
            });
            play.start();
            byte[] rb = new byte[sr * rch * 2]; // 1 s aufnehmen
            int got = 0;
            long until = System.currentTimeMillis() + 3000;
            while (got < rb.length && System.currentTimeMillis() < until) {
                int n = r.read(rb, got, Math.min(4096, rb.length - got));
                if (n <= 0) break;
                got += n;
            }
            play.join(3000);
            int frames = got / (rch * 2);
            double re = 0, im = 0, all = 0;
            boolean anyNonZero = false;
            for (int i = 0; i < frames; i++) {
                int off = i * rch * 2;
                float v = (short) ((rb[off] & 0xff) | (rb[off + 1] << 8)) / 32768f;
                if (v != 0) anyNonZero = true;
                all += v * v;
                re += v * Math.cos(2 * Math.PI * 1000 * i / sr);
                im += v * Math.sin(2 * Math.PI * 1000 * i / sr);
            }
            double toneAmp = frames > 0 ? 2 * Math.sqrt(re * re + im * im) / frames : 0;
            if (toneAmp > 0.02) {
                return "<html><font color='#4ade80'><b>Virtuelles Mikro funktioniert!</b></font> Windows liefert den Ton an \""
                        + cap.getName() + "\". Discord, OBS, Minecraft usw. koennen es als Mikrofon benutzen.</html>";
            }
            double rmsAll = frames > 0 ? Math.sqrt(all / frames) : 0;
            if (!anyNonZero || rmsAll < 0.002) {
                return "<html><font color='#f87171'>Am virtuellen Mikro kommt nur Stille an.</font> Pruefe: Windows-Einstellungen &gt; "
                        + "Datenschutz &gt; Mikrofon &gt; \"Desktop-Apps Zugriff erlauben\" an, und CABLE Output nicht stummgeschaltet.</html>";
            }
            return String.format("<html><font color='#facc15'>Testton kam nur sehr leise an (%.3f).</font> In den Windows-Sound-Einstellungen "
                    + "bei CABLE Output den Pegel auf 100 %% stellen.</html>", toneAmp);
        } catch (Exception e) {
            return "<html><font color='#f87171'>Test fehlgeschlagen:</font> " + e.getMessage() + "</html>";
        } finally {
            if (o != null) { o.stop(); o.close(); }
            if (r != null) { r.stop(); r.close(); }
        }
    }

    // ---------------- Tonart-Erkennung ----------------
    static final float KEY_SECONDS = 15f;

    static String keyName(int key, int scale) {
        return NOTES[key] + (scale == 1 ? " Dur" : " Moll");
    }

    static float sum(float[] a) {
        float s = 0;
        for (float v : a) s += v;
        return s;
    }

    void toggleKeyDetect() {
        if (keyListening) { finishKey(); return; }
        Arrays.fill(settings.pcHist, 0f);
        settings.collecting = true;
        keyListening = true;
        sync();
        if (!keyListening) return; // Start fehlgeschlagen
        keyBtn.setText("\u25A0  Fertig");
        status.setText("Tonart-Erkennung: sing oder summ jetzt deine Melodie (am besten zum Beat) ...");
        keyTimer = new javax.swing.Timer(250, e -> keyTick());
        keyTimer.start();
    }

    void keyTick() {
        float total = sum(settings.pcHist);
        String guess = "";
        if (total > 2f) {
            int[] k = detectKey(settings.pcHist);
            guess = "  Bisher: <b>" + keyName(k[0], k[1]) + "</b>";
        }
        status.setText(String.format("<html>Tonart-Erkennung: sing weiter ... %.0f / %.0f s gesungen.%s</html>", total, KEY_SECONDS, guess));
        if (total >= KEY_SECONDS) finishKey();
    }

    void stopKeyUi() {
        keyListening = false;
        settings.collecting = false;
        if (keyTimer != null) { keyTimer.stop(); keyTimer = null; }
        if (keyBtn != null) keyBtn.setText("\u266B  Tonart erkennen");
    }

    void finishKey() {
        float total = sum(settings.pcHist);
        stopKeyUi();
        sync();
        if (total < 3f) {
            status.setText(String.format("<html><font color='#facc15'>Zu wenig gesungen (%.0f s).</font> Druecke nochmal \"Tonart erkennen\" und sing laenger.</html>", total));
            return;
        }
        int[] k = detectKey(settings.pcHist);
        keyBox.setSelectedIndex(k[0]);
        scaleBox.setSelectedIndex(k[1]);
        int relKey = k[1] == 1 ? (k[0] + 9) % 12 : (k[0] + 3) % 12;
        String sure = k[2] >= 60 ? "sehr sicher" : k[2] >= 30 ? "ziemlich sicher" : "unsicher - sing ruhig nochmal laenger";
        status.setText("<html><font color='#4ade80'>Tonart erkannt: <b>" + keyName(k[0], k[1]) + "</b></font> (" + sure
                + "). Gleiche Toene wie " + keyName(relKey, k[1] == 1 ? 2 : 1) + ", ist also beides richtig.</html>");
    }

    void restartIfRunning() {
        if (!audio.running) return;
        audio.stop();
        sync();
    }

    void applyMonitor() {
        boolean on = testing || monCheck.isSelected();
        String err = audio.setMonitor(monInfo(), on);
        if (err != null) status.setText("<html><font color='#f87171'>Lautsprecher konnte nicht geoeffnet werden:</font> " + err + "</html>");
    }

    void updateButtons() {
        startBtn.setText(live ? "■  Stop" : "▶  Start");
        testBtn.setText(testing ? "■  Test aus" : "♫  Test");
        if (status == null) return;
        if (testing && live) {
            status.setText("Laeuft fuer Discord - und du hoerst dich gerade selbst (Test).");
        } else if (testing) {
            status.setText("<html>Test laeuft: Sprich oder sing - du hoerst dich ueber <b>" + monBox.getSelectedItem()
                    + "</b>. Kopfhoerer benutzen, sonst pfeift es!</html>");
        } else if (live) {
            status.setText("Laeuft fuer Discord (" + audio.sr + " Hz). In Discord als Mikro \"CABLE Output\" waehlen."
                    + (monCheck.isSelected() ? " Mithoeren ist an." : ""));
        } else if (audio.engine == null && !status.getText().contains("f87171") && !status.getText().contains("facc15")) {
            status.setText("Gestoppt.");
        }
    }

    void setMode(int m) {
        setModeUi(m);
        saveProps();
    }

    void setModeUi(int m) {
        settings.mode = m;
        boolean ultra = m == 1;
        normalBtn.setSelected(!ultra);
        ultraBtn.setSelected(ultra);
        retune.setEnabled(!ultra);
        soft.setEnabled(!ultra);
        strength.setEnabled(!ultra);
        modeInfo.setText(ultra
                ? "<html><div style='width:330px'><b>ULTRA:</b> jeder gehaltene Ton sitzt praktisch perfekt. Staerke, Geschwindigkeit und Weichheit regelt das Programm selbst.</html>"
                : "<html><div style='width:330px'><b>Normal:</b> Autotune hoerbar, aber nicht uebertrieben. Mit den Reglern feinjustierbar.</html>");
    }

    void pushAll() {
        settings.key = keyBox.getSelectedIndex();
        settings.scale = scaleBox.getSelectedIndex();
        settings.retuneMs = retune.get();
        settings.soft = soft.get() / 100f;
        settings.strength = strength.get() / 100f;
        settings.offset = offset.get();
        settings.mix = mix.get() / 100f;
        settings.inGain = inGain.get() / 100f;
        settings.outGain = outGain.get() / 100f;
        settings.monGain = monGain.get() / 100f;
        settings.gateDb = gate.get();
        settings.rev = revS.get() / 100f;
        settings.echo = echoS.get() / 100f;
        settings.dbl = dblS.get() / 100f;
        settings.air = airS.get() / 100f;
        settings.comp = compS.get() / 100f;
        settings.formant = formS.get() / 100f;
        settings.harm = harmBox.getSelectedIndex();
        settings.harmLvl = harmLvlS.get() / 100f;
    }

    /** Ein Regler wurde von Hand bewegt -> Preset-Auswahl passt evtl. nicht mehr. */
    void changed() {
        if (loading) return;
        Preset p = (Preset) presetBox.getSelectedItem();
        if (p != null && !matches(p)) {
            loading = true;
            presetBox.setSelectedIndex(-1);
            loading = false;
        }
        saveProps();
    }

    boolean matches(Preset p) {
        return (p.key < 0 || p.key == keyBox.getSelectedIndex()) && (p.scale < 0 || p.scale == scaleBox.getSelectedIndex()) && p.retune == retune.get()
                && p.formant == formS.get() && p.harm == harmBox.getSelectedIndex() && p.harmLvl == harmLvlS.get()
                && p.strength == strength.get() && p.offset == offset.get() && p.mix == mix.get() && p.soft == soft.get()
                && p.rev == revS.get() && p.echo == echoS.get() && p.dbl == dblS.get() && p.air == airS.get() && p.comp == compS.get();
    }

    void applyPreset(Preset p) {
        loading = true;
        if (p.key >= 0) keyBox.setSelectedIndex(p.key);
        if (p.scale >= 0) scaleBox.setSelectedIndex(p.scale);
        else if (scaleBox.getSelectedIndex() == 7) scaleBox.setSelectedIndex(0); // Roboter-Skala nicht behalten
        formS.set(p.formant);
        harmBox.setSelectedIndex(Math.max(0, Math.min(HARM_NAMES.length - 1, p.harm)));
        harmLvlS.set(p.harmLvl);
        retune.set(p.retune);
        soft.set(p.soft);
        strength.set(p.strength);
        offset.set(p.offset);
        mix.set(p.mix);
        revS.set(p.rev);
        echoS.set(p.echo);
        dblS.set(p.dbl);
        airS.set(p.air);
        compS.set(p.comp);
        loading = false;
        pushAll();
        saveProps();
    }

    void reloadPresetBox(String select) {
        loading = true;
        presetBox.removeAllItems();
        for (Preset p : builtinPresets()) presetBox.addItem(p);
        List<String> names = new ArrayList<>();
        for (String k : props.stringPropertyNames()) if (k.startsWith("custom.")) names.add(k.substring(7));
        names.sort(String.CASE_INSENSITIVE_ORDER);
        for (String n : names) {
            try { presetBox.addItem(Preset.decode(n, props.getProperty("custom." + n))); } catch (Exception ignored) { }
        }
        presetBox.setSelectedIndex(-1);
        if (select != null)
            for (int i = 0; i < presetBox.getItemCount(); i++)
                if (presetBox.getItemAt(i).name.equals(select)) presetBox.setSelectedIndex(i);
        loading = false;
    }

    void savePreset() {
        String n = JOptionPane.showInputDialog(frame, "Name fuer dein Preset:", "Preset speichern", JOptionPane.PLAIN_MESSAGE);
        if (n == null) return;
        n = n.trim().replace("=", "").replace(":", "");
        if (n.isEmpty()) return;
        for (Preset b : builtinPresets()) {
            if (b.name.equalsIgnoreCase(n)) {
                JOptionPane.showMessageDialog(frame, "Diesen Namen hat schon ein eingebautes Preset.");
                return;
            }
        }
        Preset p = new Preset(n, keyBox.getSelectedIndex(), scaleBox.getSelectedIndex(), retune.get(),
                strength.get(), offset.get(), mix.get(), soft.get(), false)
                .fx(revS.get(), echoS.get(), dblS.get(), airS.get(), compS.get())
                .voice(formS.get(), harmBox.getSelectedIndex(), harmLvlS.get());
        props.setProperty("custom." + n, p.encode());
        reloadPresetBox(n);
        saveProps();
    }

    void deletePreset() {
        Preset p = (Preset) presetBox.getSelectedItem();
        if (p == null || p.builtin) {
            JOptionPane.showMessageDialog(frame, "Waehle zuerst eine eigene Vorlage (unter [Eigene]) aus.");
            return;
        }
        if (JOptionPane.showConfirmDialog(frame, "Preset \"" + p.name + "\" loeschen?", "Loeschen",
                JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        props.remove("custom." + p.name);
        reloadPresetBox(null);
        saveProps();
    }

    int intProp(String k, int def) {
        try { return Integer.parseInt(props.getProperty(k, String.valueOf(def)).trim()); } catch (Exception e) { return def; }
    }

    void loadProps() {
        if (Files.exists(CONFIG)) {
            try (Reader r = Files.newBufferedReader(CONFIG)) { props.load(r); } catch (Exception ignored) { }
        }
    }

    void saveProps() {
        if (loading || keyBox == null || monGain == null) return;
        props.setProperty("key", "" + keyBox.getSelectedIndex());
        props.setProperty("scale", "" + scaleBox.getSelectedIndex());
        props.setProperty("retune", "" + retune.get());
        props.setProperty("soft", "" + soft.get());
        props.setProperty("strength", "" + strength.get());
        props.setProperty("offset", "" + offset.get());
        props.setProperty("mix", "" + mix.get());
        props.setProperty("inGain", "" + inGain.get());
        props.setProperty("outGain", "" + outGain.get());
        props.setProperty("monGain", "" + monGain.get());
        props.setProperty("gate", "" + gate.get());
        props.setProperty("mode", "" + settings.mode);
        props.setProperty("rev", "" + revS.get());
        props.setProperty("echo", "" + echoS.get());
        props.setProperty("dbl", "" + dblS.get());
        props.setProperty("air", "" + airS.get());
        props.setProperty("comp", "" + compS.get());
        props.setProperty("formant", "" + formS.get());
        props.setProperty("harm", "" + harmBox.getSelectedIndex());
        props.setProperty("harmLvl", "" + harmLvlS.get());
        Preset p = (Preset) presetBox.getSelectedItem();
        if (p != null) props.setProperty("preset", p.name); else props.remove("preset");
        if (inBox.getSelectedItem() != null) props.setProperty("dev.in", (String) inBox.getSelectedItem());
        if (outBox.getSelectedItem() != null) props.setProperty("dev.out", (String) outBox.getSelectedItem());
        if (monBox.getSelectedItem() != null) props.setProperty("dev.mon", (String) monBox.getSelectedItem());
        props.setProperty("dev.monOn", "" + monCheck.isSelected());
        if (autoCheck != null) props.setProperty("autostart", "" + autoCheck.isSelected());
        try (Writer w = Files.newBufferedWriter(CONFIG)) { props.store(w, "Autotune Mic"); } catch (Exception ignored) { }
    }

    void quit() {
        saveProps();
        audio.stop();
        System.exit(0);
    }

    // ======================================================================
    // Selbsttest (ohne Audio-Geraete)
    // ======================================================================
    static float measure(Engine probe, float[] sig, int from, int len) {
        Engine e = new Engine(probe.sr, probe.s);
        float[] h = e.hist;
        int n = Math.min(Engine.HN, len / 2);
        for (int k = 0; k < n; k++) h[Engine.HN - n + k] = 0.5f * (sig[from + 2 * k] + sig[from + 2 * k + 1]);
        return e.yin(h, probe.sr / 2);
    }

    static float[] voice(int sr, double[] freqAt, int len) {
        float[] x = new float[len];
        double ph = 0;
        for (int i = 0; i < len; i++) {
            ph += 2 * Math.PI * freqAt[i] / sr;
            double v = 0;
            for (int h = 1; h <= 8; h++) v += Math.sin(h * ph) / h;
            x[i] = (float) (0.25 * v);
        }
        return x;
    }

    static double mag(float[] x, int from, int sr, double freq) {
        int n = 8192;
        double re = 0, im = 0;
        for (int i = 0; i < n; i++) {
            double w = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / n);
            double a = 2 * Math.PI * freq * i / sr;
            re += x[from + i] * w * Math.cos(a);
            im -= x[from + i] * w * Math.sin(a);
        }
        return Math.sqrt(re * re + im * im);
    }

    static double centroid(float[] x, int from, int sr) {
        int n = 8192;
        double num = 0, den = 0;
        for (int b = 1; b * (double) sr / n < 5000; b++) {
            double re = 0, im = 0;
            for (int i = 0; i < n; i++) {
                double w = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / n);
                double a = 2 * Math.PI * b * i / n;
                re += x[from + i] * w * Math.cos(a);
                im -= x[from + i] * w * Math.sin(a);
            }
            double mag = Math.sqrt(re * re + im * im);
            num += mag * b * (double) sr / n;
            den += mag;
        }
        return num / den;
    }

    static float[] run(Engine e, float[] x) {
        float[] y = x.clone();
        for (int i = 0; i + BLOCK <= y.length; i += BLOCK) {
            float[] blk = Arrays.copyOfRange(y, i, i + BLOCK);
            e.process(blk, BLOCK);
            System.arraycopy(blk, 0, y, i, BLOCK);
        }
        return y;
    }

    static boolean check(String label, Engine e, float[] y, double target) {
        float outF = measure(e, y, y.length - 4096, 4096);
        double cents = 1200 * Math.log(outF / target) / Math.log(2);
        boolean pass = Math.abs(cents) < 15;
        System.out.printf("%-34s -> %6.1f Hz (Ziel %.2f Hz, %+.1f Cent)  %s%n", label, outF, target, cents, pass ? "OK" : "FEHLER");
        return pass;
    }

    static void selftest() {
        int sr = 48000;
        Settings s = new Settings();
        boolean ok = true;
        int len = sr * 2;

        double[][] cases = {{452, 440}, {300, 293.66}, {150, 146.83}, {210, 207.65}, {620, 622.25}};
        for (double[] cs : cases) {
            double[] f = new double[len];
            Arrays.fill(f, cs[0]);
            Engine e = new Engine(sr, s);
            ok &= check(String.format("Chromatisch %.0f Hz", cs[0]), e, run(e, voice(sr, f, len)), cs[1]);
        }

        s.scale = 1; s.key = 0;
        {
            double[] f = new double[len];
            Arrays.fill(f, 285.0);
            Engine e = new Engine(sr, s);
            ok &= check("C-Dur 285 Hz (-> D4)", e, run(e, voice(sr, f, len)), 293.66);
        }
        s.scale = 0; s.offset = 7;
        {
            double[] f = new double[len];
            Arrays.fill(f, 220.0);
            Engine e = new Engine(sr, s);
            ok &= check("Tonhoehe +7, 220 Hz (-> E4)", e, run(e, voice(sr, f, len)), 329.63);
        }
        s.offset = 0;

        // Vibrato um A3 herum: hart = glattgebuegelt, weich = bleibt teilweise, aber kein Springen auf Nachbartoene
        for (float[] cfg : new float[][]{{0.2f, 25f}, {0.5f, 34f}, {0.85f, 40f}}) {
            s.soft = cfg[0];
            double[] f = new double[len];
            for (int i = 0; i < len; i++) f[i] = 220 * Math.pow(2, 0.35 * Math.sin(2 * Math.PI * 5.5 * i / sr) / 12);
            Engine e = new Engine(sr, s);
            float[] y = run(e, voice(sr, f, len));
            float[] x = voice(sr, f, len);
            double maxDev = 0, inDev = 0;
            for (int p = len / 2; p + 2048 <= len; p += 1024) {
                float of = measure(e, y, p, 2048);
                float inf = measure(e, x, p, 2048);
                if (of > 0) maxDev = Math.max(maxDev, Math.abs(1200 * Math.log(of / 220.0) / Math.log(2)));
                if (inf > 0) inDev = Math.max(inDev, Math.abs(1200 * Math.log(inf / 220.0) / Math.log(2)));
            }
            System.out.printf("   (Eingang schwankt dabei um max. %.1f Cent)%n", inDev);
            boolean pass = maxDev < cfg[1];
            ok &= pass;
            System.out.printf("%-34s -> max. %.1f Cent Abweichung von A3  %s%n",
                    String.format("Vibrato +-35 ct, Weichheit %.0f%%", cfg[0] * 100), maxDev, pass ? "OK" : "FEHLER");
        }
        s.soft = 0.5f;

        // NORMAL vs. ULTRA: schiefer gehaltener Ton (+40 Cent) mit Vibrato, Saenger-Einstellungen
        for (int mode = 0; mode <= 1; mode++) {
            s.mode = mode; s.retuneMs = 70; s.strength = 0.9f; s.soft = 0.75f;
            double[] f = new double[len];
            for (int i = 0; i < len; i++) f[i] = 220 * Math.pow(2, (0.30 + 0.25 * Math.sin(2 * Math.PI * 5.5 * i / sr)) / 12);
            Engine e = new Engine(sr, s);
            float[] y = run(e, voice(sr, f, len));
            double sumC = 0, maxDev = 0; int cnt = 0;
            for (int p = len / 2; p + 2048 <= len; p += 1024) {
                float of = measure(e, y, p, 2048);
                if (of <= 0) continue;
                double c = 1200 * Math.log(of / 220.0) / Math.log(2);
                sumC += c; cnt++;
                maxDev = Math.max(maxDev, Math.abs(c));
            }
            double avg = sumC / cnt;
            boolean pass = mode == 0 ? (Math.abs(avg) < 15 && maxDev > 10) : (maxDev < 14);
            ok &= pass;
            System.out.printf("%-34s -> im Schnitt %+.1f Cent, max. %.1f Cent daneben  %s%n",
                    (mode == 0 ? "NORMAL" : "ULTRA") + ": +30 ct schief + Vibrato", avg, maxDev, pass ? "OK" : "FEHLER");
        }
        // ULTRA: Gleiten von C4 nach D4 muss sauber auf D4 landen
        {
            s.mode = 1;
            double[] f = new double[len];
            for (int i = 0; i < len; i++) {
                double t = (double) i / sr;
                double semi = t < 0.8 ? 0 : t < 0.95 ? 2 * (t - 0.8) / 0.15 : 2;
                f[i] = 261.63 * Math.pow(2, (semi + 0.25) / 12);
            }
            Engine e = new Engine(sr, s);
            ok &= check("ULTRA: Gleiten C4 -> D4 (+25 ct)", e, run(e, voice(sr, f, len)), 293.66);
        }
        s.mode = 0; s.retuneMs = 0; s.strength = 1; s.soft = 0.5f;

        // Klangfarbe: Stimme mit Formant bei ~1200 Hz um +5 Halbtoene verschieben.
        // Gesangs-Autotune (PSOLA) laesst den Klangschwerpunkt fast gleich, ein einfacher
        // Pitch-Shifter wuerde ihn um Faktor 1,33 nach oben schieben (Mickey-Mouse).
        {
            s.strength = 0; s.offset = 5;
            float[] x = new float[len];
            double ph = 0;
            for (int i = 0; i < len; i++) {
                ph += 2 * Math.PI * 180 / sr;
                double v = 0;
                for (int h = 1; h <= 25; h++) {
                    double fh = 180.0 * h;
                    v += Math.exp(-Math.pow((fh - 1200) / 400, 2)) * Math.sin(h * ph);
                }
                x[i] = (float) (0.15 * v);
            }
            Engine e = new Engine(sr, s);
            float[] y = run(e, x);
            double cIn = centroid(x, len - 8192, sr), cOut = centroid(y, len - 8192, sr);
            boolean pass = Math.abs(cOut / cIn - 1) < 0.12;
            ok &= pass;
            System.out.printf("%-34s -> Klangschwerpunkt %.0f Hz -> %.0f Hz (x%.2f)  %s%n",
                    "Klangfarbe bei +5 HT", cIn, cOut, cOut / cIn, pass ? "OK" : "FEHLER");
            s.strength = 1; s.offset = 0;
        }

        // Klangfarbe-Regler: heller (120 %) -> Klangschwerpunkt hoch, Tonhoehe bleibt gleich
        {
            s.strength = 0; s.formant = 1.2f;
            float[] x = new float[len];
            double ph = 0;
            for (int i = 0; i < len; i++) {
                ph += 2 * Math.PI * 180 / sr;
                double v = 0;
                for (int h = 1; h <= 25; h++) v += Math.exp(-Math.pow((180.0 * h - 1200) / 400, 2)) * Math.sin(h * ph);
                x[i] = (float) (0.15 * v);
            }
            Engine e = new Engine(sr, s);
            float[] y = run(e, x);
            double cIn = centroid(x, len - 8192, sr), cOut = centroid(y, len - 8192, sr);
            float outF = measure(e, y, len - 4096, 4096);
            boolean pass = cOut / cIn > 1.1 && Math.abs(1200 * Math.log(outF / 180.0) / Math.log(2)) < 15;
            ok &= pass;
            System.out.printf("%-34s -> Schwerpunkt x%.2f, Tonhoehe %.1f Hz (bleibt 180)  %s%n",
                    "Klangfarbe heller 120 %", cOut / cIn, outF, pass ? "OK" : "FEHLER");
            s.formant = 1f; s.strength = 1;
        }

        // Harmonie: Oktave hoch muss deutlich Energie bei 2 x Grundton hinzufuegen
        {
            s.harm = 2; s.harmLvl = 0.6f;
            double[] f = new double[len];
            Arrays.fill(f, 220);
            float[] x = voice(sr, f, len);
            Engine e = new Engine(sr, s);
            float[] y = run(e, x);
            double fifth = 220 * Math.pow(2, 7 / 12.0);
            double m1 = mag(y, len - 8192, sr, 220), m2 = mag(y, len - 8192, sr, fifth);
            double m0 = mag(x, len - 8192, sr, fifth) / mag(x, len - 8192, sr, 220);
            boolean pass = m2 / m1 > 0.2 && m0 < 0.05;
            ok &= pass;
            System.out.printf("%-34s -> Quinte/Grundton = %.2f (ohne Harmonie %.2f)  %s%n", "Harmonie Quinte hoch", m2 / m1, m0, pass ? "OK" : "FEHLER");
            s.harm = 0; s.harmLvl = 0;
        }

        // Ohne Korrektur muss die Stimme sauber (nur verzoegert) durchkommen
        {
            s.strength = 0;
            double[] f = new double[len];
            for (int i = 0; i < len; i++) f[i] = 196 * Math.pow(2, 2.0 * i / len / 12);
            float[] x = voice(sr, f, len);
            Engine e = new Engine(sr, s);
            float[] y = run(e, x);
            double snr = -99;
            int L = e.latency;
            for (int lag = e.latency - e.pMax; lag <= e.latency + e.pMax; lag++) {
                double sig = 0, err = 0;
                for (int i = len / 2; i < len; i++) {
                    double ref = Math.tanh(x[i - lag]);
                    sig += ref * ref;
                    double d = y[i] - ref;
                    err += d * d;
                }
                double v = 10 * Math.log10(sig / Math.max(err, 1e-12));
                if (v > snr) { snr = v; L = lag; }
            }
            boolean pass = snr > 15;
            ok &= pass;
            System.out.printf("%-34s -> %.1f dB Abstand zum Original, Latenz %.0f ms  %s%n",
                    "Durchleiten ohne Korrektur", snr, L * 1000.0 / sr, pass ? "OK" : "FEHLER");
            s.strength = 1;
        }

        // Tonart-Erkennung: Melodien in bekannten Tonarten "singen" (leicht schief + Vibrato)
        {
            Object[][] melodies = {
                    {"A Moll", 9, 2, new int[]{69, 72, 76, 69, 67, 64, 62, 60, 59, 57, 64, 69}},
                    {"D Dur", 2, 1, new int[]{62, 66, 69, 74, 73, 71, 69, 67, 66, 64, 62, 69, 62}},
                    {"F# Moll", 6, 2, new int[]{54, 57, 61, 66, 64, 61, 59, 57, 56, 54, 61, 54}},
                    {"Eb Dur", 3, 1, new int[]{63, 67, 70, 75, 74, 72, 70, 68, 67, 65, 63, 70, 63}},
            };
            for (Object[] mel : melodies) {
                int[] notes = (int[]) mel[3];
                int noteLen = (int) (sr * 0.55), gap = sr / 10;
                int total = notes.length * (noteLen + gap);
                double[] f = new double[total];
                float[] amp = new float[total];
                for (int n = 0; n < notes.length; n++) {
                    double detune = ((n * 37) % 41 - 20) / 100.0; // bis +-20 Cent daneben
                    double dur = (n == 0 || n == notes.length - 1) ? 1.0 : 1.0;
                    for (int i = 0; i < noteLen; i++) {
                        int at = n * (noteLen + gap) + i;
                        f[at] = 440 * Math.pow(2, (notes[n] - 69 + detune + 0.15 * Math.sin(2 * Math.PI * 5 * i / sr)) / 12);
                        amp[at] = (float) dur;
                    }
                }
                for (int i = 0; i < total; i++) if (f[i] == 0) f[i] = 200;
                float[] x = voice(sr, f, total);
                for (int i = 0; i < total; i++) x[i] *= amp[i];
                Arrays.fill(s.pcHist, 0f);
                s.collecting = true;
                Engine e = new Engine(sr, s);
                run(e, x);
                s.collecting = false;
                int[] k = detectKey(s.pcHist);
                int wantKey = (int) mel[1], wantScale = (int) mel[2];
                int relKey = wantScale == 1 ? (wantKey + 9) % 12 : (wantKey + 3) % 12;
                boolean exact = k[0] == wantKey && k[1] == wantScale;
                boolean relative = k[0] == relKey && k[1] != wantScale;
                ok &= exact || relative;
                System.out.printf("%-34s -> erkannt %s (Sicherheit %d %%)  %s%n", "Tonart: Melodie in " + mel[0],
                        keyName(k[0], k[1]), k[2], exact ? "OK" : relative ? "OK (Paralleltonart, gleiche Toene)" : "FEHLER");
            }
        }

        // Melodic-Rap-Preset mit allen Effekten: Ton stimmt trotzdem, Hall klingt nach, nichts uebersteuert
        {
            Preset p = builtinPresets().get(0);
            s.retuneMs = p.retune; s.strength = p.strength / 100f; s.soft = p.soft / 100f;
            s.rev = p.rev / 100f; s.echo = p.echo / 100f; s.dbl = p.dbl / 100f; s.air = p.air / 100f; s.comp = p.comp / 100f;
            double[] f = new double[len];
            Arrays.fill(f, 452);
            float[] x = voice(sr, f, len);
            int stop = len * 3 / 4;
            for (int i = stop; i < len; i++) x[i] = 0;
            Engine e = new Engine(sr, s);
            s.gateDb = -80;
            float[] y = run(e, x);
            float outF = measure(e, y, stop - 4096 - 2048, 4096);
            double cents = 1200 * Math.log(outF / 440.0) / Math.log(2);
            double tail = 0, peak = 0;
            boolean finite = true;
            for (int i = 0; i < len; i++) {
                if (!Float.isFinite(y[i])) finite = false;
                peak = Math.max(peak, Math.abs(y[i]));
            }
            int t0 = stop + e.latency + sr / 10, t1 = t0 + sr / 10;
            for (int i = t0; i < t1; i++) tail += y[i] * y[i];
            tail = Math.sqrt(tail / (t1 - t0));
            boolean pass = Math.abs(cents) < 15 && tail > 0.003 && finite && peak < 0.99;
            ok &= pass;
            System.out.printf("%-34s -> %.1f Hz (%+.1f Cent), Nachhall %.3f, Spitze %.2f  %s%n",
                    p.name + " (alle Effekte)", outF, cents, tail, peak, pass ? "OK" : "FEHLER");
            s.rev = s.echo = s.dbl = s.air = s.comp = 0;
            s.retuneMs = 0; s.strength = 1; s.soft = 0.5f; s.gateDb = -50;
        }

        // Jede Vorlage einmal durchspielen: kein Uebersteuern, keine Stille, keine kaputten Werte
        {
            int bad = 0;
            double[] f = new double[sr];
            for (int i = 0; i < sr; i++) f[i] = 200 * Math.pow(2, (0.3 * Math.sin(2 * Math.PI * 5 * i / sr)) / 12);
            float[] x = voice(sr, f, sr);
            for (Preset p : builtinPresets()) {
                Settings t = new Settings();
                t.key = 0; t.scale = p.scale >= 0 ? p.scale : 0;
                t.retuneMs = p.retune; t.strength = p.strength / 100f; t.soft = p.soft / 100f; t.offset = p.offset; t.mix = p.mix / 100f;
                t.rev = p.rev / 100f; t.echo = p.echo / 100f; t.dbl = p.dbl / 100f; t.air = p.air / 100f; t.comp = p.comp / 100f;
                t.formant = p.formant / 100f; t.harm = p.harm; t.harmLvl = p.harmLvl / 100f;
                t.outGain = 1.7f; // wie bei dir eingestellt
                Engine e = new Engine(sr, t);
                float[] y = run(e, x);
                double peak = 0, rms = 0;
                boolean finite = true;
                for (int i = sr / 2; i < sr; i++) {
                    if (!Float.isFinite(y[i])) finite = false;
                    peak = Math.max(peak, Math.abs(y[i]));
                    rms += y[i] * y[i];
                }
                rms = Math.sqrt(rms / (sr / 2.0));
                boolean pass = finite && peak <= 0.99 && rms > 0.02;
                if (!pass) {
                    bad++;
                    System.out.printf("   Vorlage %-30s Spitze %.2f, Pegel %.3f  FEHLER%n", p.name, peak, rms);
                }
            }
            ok &= bad == 0;
            System.out.printf("%-34s -> %d Vorlagen, %d mit Problemen  %s%n", "Alle Vorlagen (Ausgang 170 %)",
                    builtinPresets().size(), bad, bad == 0 ? "OK" : "FEHLER");
        }

        // Geschwindigkeit
        {
            double[] f = new double[sr * 10];
            Arrays.fill(f, 200);
            float[] src = voice(sr, f, sr * 10);
            float[] blk = new float[BLOCK];
            Engine e = new Engine(sr, s);
            long t0 = System.nanoTime();
            for (int i = 0; i + BLOCK <= src.length; i += BLOCK) {
                System.arraycopy(src, i, blk, 0, BLOCK);
                e.process(blk, BLOCK);
            }
            double ms = (System.nanoTime() - t0) / 1e6;
            System.out.printf("10 s Audio in %.0f ms verarbeitet (%.1f %% CPU-Last eines Kerns)%n", ms, ms / 100.0);
        }

        System.out.println(ok ? "SELBSTTEST BESTANDEN" : "SELBSTTEST FEHLGESCHLAGEN");
        System.exit(ok ? 0 : 1);
    }

    /** Rendert die Oberflaeche in ein PNG (zum Pruefen ohne Bildschirm-Zugriff). */
    static void screenshot(String file) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            setupLook();
            AutotuneMic app = new AutotuneMic();
            app.build();
            JComponent cp = (JComponent) app.frame.getContentPane();
            BufferedImage im = new BufferedImage(cp.getWidth(), cp.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = im.createGraphics();
            cp.paint(g);
            g.dispose();
            try { ImageIO.write(im, "png", new File(file)); } catch (IOException e) { throw new UncheckedIOException(e); }
            System.out.println("Mikrofone: " + app.inBox.getItemCount() + ", Ausgaben: " + app.outBox.getItemCount()
                    + ", Lautsprecher: " + app.monBox.getItemCount() + ", aktiv: " + app.inBox.isEnabled());
            app.frame.dispose();
        });
        System.exit(0);
    }

    static void listDevices() {
        for (Mixer.Info mi : AudioSystem.getMixerInfo()) {
            System.out.println((Audio.isCapture(mi) ? "[Aufnahme] " : "") + (Audio.isPlayback(mi) ? "[Wiedergabe] " : "") + mi.getName());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--selftest")) { selftest(); return; }
        if (args.length > 0 && args[0].equals("--devices")) { listDevices(); return; }
        if (args.length > 0 && args[0].equals("--cabletest")) {
            AutotuneMic app = new AutotuneMic();
            app.scanDevices();
            Mixer.Info out = null;
            String outName = null;
            for (Map.Entry<String, Mixer.Info> en : app.playMap.entrySet())
                if (en.getKey().toLowerCase().startsWith("cable input")) { out = en.getValue(); outName = en.getKey(); }
            Mixer.Info cap = outName != null ? app.cableCapture(outName) : null;
            System.out.println("Kabel: " + outName + " -> " + (cap != null ? cap.getName() : "nicht gefunden"));
            if (out != null && cap != null) System.out.println(cableTest(out, cap).replaceAll("<[^>]+>", ""));
            System.exit(0);
        }
        if (args.length > 1 && args[0].equals("--screenshot")) { screenshot(args[1]); return; }
        System.setProperty("awt.useSystemAAFontSettings", "on");
        SwingUtilities.invokeLater(() -> {
            setupLook();
            new AutotuneMic().build();
        });
    }
}
