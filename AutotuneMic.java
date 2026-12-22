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
            "Chor (Oktave hoch + tief)", "Dur-Akkord (Terz + Quinte)", "Moll-Akkord (Terz + Quinte)",
            "Perfekte Harmonie (Terz + Quinte + Oktave tief)", "Terz hoch + Terz tief", "Voller Chor (4 Stimmen)",
            "Gospel (Terz + Quinte + Oktave hoch)", "Terz hoch (Duett)"};
    // Terzen (3/4, -3/-4) und Quinten (7, -5) werden bei eingestellter Tonart in der Tonleiter gezaehlt
    static final int[][] HARM = {{}, {12}, {7}, {12, 7}, {-12}, {12, -12}, {4, 7}, {3, 7},
            {4, 7, -12}, {4, -3}, {4, 7, 12, -12}, {4, 7, 12}, {4}};
    static final int MAXH = 4;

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
        // Auto-Tonart: Tonart wird live aus dem Gesang bestimmt (wie ein Produzent, der die Tonart des Songs einstellt)
        volatile boolean autoKey = false;
        volatile int akKey = -1, akScale = 0, akConf = 0;

        Settings copy() {
            Settings c = new Settings();
            c.key = key; c.scale = scale; c.retuneMs = retuneMs; c.strength = strength; c.offset = offset; c.mix = mix; c.soft = soft;
            c.inGain = inGain; c.outGain = outGain; c.monGain = monGain; c.gateDb = gateDb; c.bypass = bypass; c.mode = mode;
            c.rev = rev; c.echo = echo; c.dbl = dbl; c.air = air; c.comp = comp; c.formant = formant; c.harmLvl = harmLvl; c.harm = harm;
            c.autoKey = autoKey; c.akKey = akKey; c.akScale = akScale; c.akConf = akConf;
            return c;
        }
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
        int mode = -1;                                         // -1 = Modus behalten, 0 = Normal, 1 = Ultra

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

        Preset mode(int mode) { this.mode = mode; return this; }

        String encode() {
            return key + "," + scale + "," + retune + "," + strength + "," + offset + "," + mix + "," + soft
                    + "," + rev + "," + echo + "," + dbl + "," + air + "," + comp
                    + "," + formant + "," + harm + "," + harmLvl + "," + mode;
        }

        static Preset decode(String name, String s) {
            String[] p = s.split(",");
            int[] def = {0, 0, 0, 100, 0, 100, 50, 0, 0, 0, 0, 0, 100, 0, 0, -1};
            int[] v = new int[def.length];
            for (int i = 0; i < v.length; i++) v[i] = i < p.length ? Integer.parseInt(p[i].trim()) : def[i];
            return new Preset(name, v[0], v[1], v[2], v[3], v[4], v[5], v[6], false)
                    .fx(v[7], v[8], v[9], v[10], v[11]).voice(v[12], v[13], v[14]).mode(v[15]);
        }

        @Override public String toString() { return "[" + cat + "]  " + name; }
    }

    static List<Preset> builtinPresets() {
        List<Preset> l = new ArrayList<>();
        //                     Kategorie  Name                          Geschw Staerke Weich Tonh.        Hall Echo Dopp Glanz Komp       Klangf. Harmonie Lautst.
        // --- Song: der fertige "Autotune macht schlechten Gesang perfekt"-Sound (schnell einrasten + Produktion)
        l.add(Preset.of("Song",   "Song-Sound (wie im Video)",      5, 100, 35,  0).fx(30, 16, 26, 55, 60).mode(1));
        l.add(Preset.of("Song",   "Pop-Cover (glasklar)",           8, 100, 40,  0).fx(26, 12, 20, 60, 60).mode(1));
        l.add(Preset.of("Song",   "Pop-Cover mit Chor",             8, 100, 40,  0).fx(36, 16, 30, 55, 60).voice(100, 6, 22).mode(1));
        l.add(Preset.of("Song",   "Perfekte Harmonie",              6, 100, 40,  0).fx(38, 14, 28, 55, 60).voice(100,  8, 38).mode(1));
        l.add(Preset.of("Song",   "Voller Chor (4 Stimmen)",        6, 100, 40,  0).fx(45, 16, 30, 55, 60).voice(100, 10, 40).mode(1));
        l.add(Preset.of("Song",   "Gospel-Harmonie",                6, 100, 40,  0).fx(45, 14, 28, 55, 60).voice(100, 11, 38).mode(1));
        l.add(Preset.of("Song",   "Duett (Terz drueber)",           6, 100, 40,  0).fx(32, 12, 22, 55, 60).voice(100, 12, 42).mode(1));
        l.add(Preset.of("Song",   "Live-Autotune Show (hart)",      0, 100,  0,  0).fx(24, 14, 18, 55, 65).voice(100, 12, 30).mode(2));
        l.add(Preset.of("Song",   "Hard-Tune pur",                  0, 100,  0,  0).fx(20, 10, 14, 55, 65).mode(2));
        l.add(Preset.of("Song",   "Emotional (viel Hall)",         12, 100, 45,  0).fx(55, 26, 24, 50, 55).mode(1));
        l.add(Preset.of("Song",   "Autotune hart (Effekt)",         0, 100, 10,  0).fx(24, 18, 20, 55, 65).mode(0));
        // --- Gesang: schoen, sauber, wie im Studio
        l.add(Preset.of("Gesang", "Studio-Gesang (sauber)",       40,  95, 65,  0).fx(20,  6, 12, 40, 45));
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
        final float[][] markHarm = new float[MAXH][MN];  // Harmonie-Intervall (Halbtoene) pro Marke, passend zur Tonart
        final float[] curHarm = new float[MAXH];
        // Jede Chorstimme klingt wie ein eigener Saenger: leicht andere Stimmung, Klangfarbe, Timing und Schwankung
        static final float[] H_DETUNE = {6f, -7f, 4f, -5f};         // Cent
        static final float[] H_WOBBLE_HZ = {0.31f, 0.43f, 0.37f, 0.27f};
        static final float[] H_FORMANT = {1.03f, 0.97f, 1.015f, 0.95f};
        static final float[] H_DELAY_MS = {17f, 26f, 12f, 31f};
        static final int HDN = 4096, HDM = HDN - 1;
        final float[][] hDelay = new float[MAXH][HDN];
        final int[] hDelaySamp = new int[MAXH];
        float hGain = 0.7f;
        final float[] hComp = {1f, 1f, 1f, 1f};
        int hdw = 0;
        long markCount = 0;

        // Stimmhaft-Halten: kurze Aussetzer der Tonerkennung mitten im Ton ueberbruecken
        int voiceHoldLeft = 0;
        // Auto-Tonart
        final float[] akHist = new float[12];
        float akTimer = 0;
        int effKey = 0, effScale = 0;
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
        final Voice[] harm = new Voice[MAXH];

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
            for (int h = 0; h < MAXH; h++) {
                harm[h] = new Voice();
                hDelaySamp[h] = Math.min(HDN - 1, Math.round(H_DELAY_MS[h] * sr / 1000f));
            }
        }

        void addMark(long pos, int p, float r, boolean voiced) {
            int k = (int) (markCount & MMASK);
            markPos[k] = pos;
            markP[k] = p;
            markPf[k] = curVoiced && p == curPeriod ? curPeriodF : p;
            markRatio[k] = r;
            markVoiced[k] = voiced;
            for (int h = 0; h < MAXH; h++) markHarm[h][k] = curHarm[h];
            markCount++;
        }

        /** Grains einer Stimme bis outEnd aufaddieren. harmIdx = -1: Hauptstimme, sonst Harmoniestimme 0/1. */
        void synth(Voice v, long outEnd, int harmIdx, double formant, boolean onlyVoiced) {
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
                double ratioMul = 1.0;
                if (harmIdx >= 0) {
                    double wob = 5.0 * Math.sin(2 * Math.PI * H_WOBBLE_HZ[harmIdx] * markPos[k] / sr + harmIdx * 1.7);
                    ratioMul = Math.pow(2, markHarm[harmIdx][k] / 12.0 + (H_DETUNE[harmIdx] + wob) / 1200.0);
                }
                double r = markRatio[k] * (vo ? ratioMul : 1.0);
                r = Math.max(0.4, Math.min(2.6, r));
                if (!onlyVoiced || vo) {
                    long mpos = markPos[k];
                    double ff = vo ? formant * (harmIdx >= 0 ? H_FORMANT[harmIdx] * (markHarm[harmIdx][k] <= -7 ? 0.95 : 1.0) : 1.0) : 1.0;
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
        float yin(float[] x, int sr2) { return yin(x, sr2, false); }

        /** relaxed: mitten in einem Ton auch etwas unsauberere (rauschige/hauchige) Schwingungen akzeptieren. */
        float yin(float[] x, int sr2, boolean relaxed) {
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
            if (tau < 0 && relaxed) {
                // kein klarer Treffer: tiefstes Minimum nehmen, wenn es noch deutlich periodisch ist
                int bt = -1;
                for (int t = minTau; t <= maxTau; t++) if (bt < 0 || d[t] < d[bt]) bt = t;
                if (bt > 0 && d[bt] < 0.35f) tau = bt;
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
            int[] sc = SCALES[Math.max(0, Math.min(SCALES.length - 1, effScale))];
            int rel = (((n - effKey) % 12) + 12) % 12;
            for (int v : sc) if (v == rel) return true;
            return false;
        }

        /** Aktive Tonart: eingestellt, oder bei Auto-Tonart die erkannte (bis dahin chromatisch). */
        void updateEffectiveKey() {
            if (s.autoKey) {
                if (s.akKey >= 0) { effKey = s.akKey; effScale = s.akScale; }
                else { effKey = 0; effScale = 0; }
            } else {
                effKey = s.key; effScale = s.scale;
            }
        }

        /**
         * Harmonie-Intervall passend zur Tonart: Terz/Quinte werden in der Tonleiter gezaehlt
         * (z.B. in C-Dur ueber E die Terz G, nicht G#) - so klingt der Chor wie im Studio, nicht schief.
         */
        int harmSemis(int target, int iv) {
            if (effScale == 0 || effScale == 7 || Math.abs(iv) == 12) return iv;
            int steps = iv == 7 ? 4 : (iv == 3 || iv == 4) ? 2 : (iv == -3 || iv == -4) ? -2 : iv == -5 ? -3 : 0;
            if (steps == 0 || !inScale(target)) return iv;
            int dir = steps > 0 ? 1 : -1, n = target, c = 0;
            while (c < Math.abs(steps)) {
                n += dir;
                if (Math.abs(n - target) > 12) return iv;
                if (inScale(n)) c++;
            }
            return n - target;
        }

        /** Auto-Tonart: gehaltene Toene sammeln (alte vergessen langsam) und regelmaessig neu bestimmen. */
        void autoKeyStep(float blockSec, boolean holding) {
            float decay = (float) Math.exp(-blockSec / 45.0);
            for (int i = 0; i < 12; i++) akHist[i] *= decay;
            if (holding) {
                int nr = Math.round(trackMidi);
                if (Math.abs(trackMidi - nr) < 0.45f) akHist[((nr % 12) + 12) % 12] += blockSec;
            }
            akTimer += blockSec;
            if (akTimer < 0.5f) return;
            akTimer = 0;
            float total = 0;
            for (float v : akHist) total += v;
            if (total < 3.5f) return;
            int[] k = detectKey(akHist);
            if (s.akKey < 0) {
                if (k[2] >= 30) { s.akKey = k[0]; s.akScale = k[1]; s.akConf = k[2]; }
                return;
            }
            if (sameNotes(k[0], k[1], s.akKey, s.akScale)) { s.akConf = k[2]; return; }
            if (k[2] >= 55) { s.akKey = k[0]; s.akScale = k[1]; s.akConf = k[2]; }
        }

        static boolean sameNotes(int k1, int s1, int k2, int s2) {
            int a = s1 == 1 ? k1 : (k1 + 3) % 12, b = s2 == 1 ? k2 : (k2 + 3) % 12; // auf Dur-Grundton abbilden
            return a == b;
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
            // HARD-TUNE: der klassische Live-Autotune-Effekt - jeder Ton rastet SOFORT ein,
            // auch beim Gleiten (Treppen statt Rutschen) -> das typische Autotune-"Zittern"
            boolean hard = s.mode == 2;
            float soft = ultra ? 0.1f : hard ? 0f : Math.max(0f, Math.min(1f, s.soft));
            double sum = 0;
            for (int i = 0; i < n; i++) sum += x[i] * x[i];
            float rms = (float) Math.sqrt(sum / n);
            level = rms;

            int m = n / 2;
            System.arraycopy(hist, m, hist, 0, HN - m);
            for (int k = 0; k < m; k++) hist[HN - m + k] = 0.5f * (x[2 * k] + x[2 * k + 1]);

            updateEffectiveKey();
            float db = (float) (20 * Math.log10(rms + 1e-9));
            boolean gateOpen = db > s.gateDb;
            float blockSec = (float) n / sr;
            int holdBlocks = Math.max(1, Math.round(0.15f / blockSec));
            int voiceHoldBlocks = Math.max(1, Math.round(0.06f / blockSec));
            // Nulldurchgaenge: hoch bei Zischlauten (s, sch, f), niedrig bei gesungenen Toenen
            int zc = 0;
            for (int i = 1; i < n; i++) if ((x[i] >= 0) != (x[i - 1] >= 0)) zc++;
            float zcr = (float) zc / n;
            boolean midNote = trackMidi >= 0 && unvoiced <= voiceHoldBlocks;
            float f = gateOpen ? yin(hist, sr / 2, midNote && zcr < 0.12f) : 0;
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
                    trackMidi += (midi - trackMidi) * (hard ? 1f : ultra ? 0.95f : 0.85f - 0.45f * soft);
                }

                int cand = nearestInScale(trackMidi);
                float hyst = ultra ? 0.32f : hard ? 0.18f : 0.08f + 0.35f * soft;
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

                if (hard) {
                    desired = cand - trackMidi;
                    tauMs = 1.5f;
                } else if (ultra) {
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
                int[] hiv = HARM[Math.max(0, Math.min(HARM.length - 1, s.harm))];
                for (int h = 0; h < MAXH; h++) curHarm[h] = h < hiv.length ? harmSemis(cand, hiv[h]) : 0;

                // Periode fuer die Marken: aus der geglaetteten Tonhoehe (robust gegen Oktavfehler)
                float tf = (float) (440 * Math.pow(2, (trackMidi - 69) / 12.0));
                int p = Math.round(sr / tf);
                if (p >= sr / 1100 && p <= pMax) { curPeriod = p; curPeriodF = sr / tf; voiced = true; }
            } else {
                unvoiced++;
                // kurzer Aussetzer mitten im Ton (Hauch, Rauschen): als Ton weiterbehandeln,
                // sonst wuerde kurz die unkorrigierte Stimme "durchrutschen" (klingt kaputt)
                if (curVoiced && gateOpen && zcr < 0.12f && unvoiced <= voiceHoldBlocks) voiced = true;
                if (unvoiced <= holdBlocks) {
                    desired = lastDesired;
                    tauMs = voiced ? 7f : 30f;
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

            if (s.autoKey) autoKeyStep(blockSec, unvoiced == 0 && velS < 6f);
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
            synth(main, outEnd, -1, formant, false);
            int[] iv = HARM[Math.max(0, Math.min(HARM.length - 1, s.harm))];
            float hl = s.bypass ? 0f : s.harmLvl;
            int nv = Math.min(MAXH, iv.length);
            hGain = 0.7f * (float) Math.sqrt(2.0 / Math.max(2, nv));   // mehr Stimmen = jede etwas leiser
            // Grosse Spruenge (Quinte, Oktave tief) kommen bei PSOLA etwas duenner raus -> etwas lauter, damit der Stack ausgewogen klingt
            for (int h = 0; h < MAXH; h++) {
                float hs = curHarm[h];
                hComp[h] = hs <= -11.5f ? 1.7f : Math.abs(hs) >= 5f && Math.abs(hs) <= 8f ? 1.45f : 1f;
            }
            for (int h = 0; h < MAXH; h++) {
                if (h < iv.length && hl > 0.001f) synth(harm[h], outEnd, h, formant, true);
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
                float hsum = 0f;
                for (int h = 0; h < MAXH; h++) {
                    float hv = take(harm[h], o) * hComp[h];
                    hDelay[h][hdw] = hv;
                    hsum += hDelay[h][(hdw - hDelaySamp[h]) & HDM];
                }
                hdw = (hdw + 1) & HDM;
                wet += hsum * hl * hGain;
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
        final Biquad mud = new Biquad(), deHp = new Biquad();
        float lastAir = -1;
        // De-Esser (scharfe S- und Sch-Laute zaehmen)
        float deEnvHi = 0, deEnvAll = 0, deG = 1;
        final float deA, deR;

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
            mud.peak(sr, 320, 1.0, -2.5);     // weniger "dumpf/boxy" - Standard bei Gesangsmischungen
            deHp.highpass(sr, 5500, 0.707);
            deA = 1f - (float) Math.exp(-1.0 / (0.0015 * sr));
            deR = 1f - (float) Math.exp(-1.0 / (0.060 * sr));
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
            int[] ct = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
            comb = new float[ct.length][];
            for (int i = 0; i < ct.length; i++) comb[i] = new float[(int) (ct[i] * k * 1.15)];
            combIdx = new int[ct.length];
            combLp = new float[ct.length];
            int[] at = {556, 441, 341, 225};
            ap = new float[at.length][];
            for (int i = 0; i < at.length; i++) ap[i] = new float[(int) (at[i] * k)];
            apIdx = new int[at.length];
            revHp.highpass(sr, 300, 0.707);
            pre = new float[Math.round(sr * 0.032f)];
        }

        float process(float x) {
            float air = s.air, comp = s.comp, dbl = s.dbl, echo = s.echo, rev = s.rev;
            if (air != lastAir) {
                pres.peak(sr, 3000, 1.0, 2.5 * air);
                shelf.highshelf(sr, 7500, 7.0 * air);
                lastAir = air;
            }

            // Tiefen-Filter gegen Brummen/Poltern, etwas weniger Mitten-Matsch
            float y = mud.process(hp.process(x));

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

            // De-Esser: nur wenn die Hoehen (S-Laute) im Verhaeltnis zu laut werden, diese leiser machen
            {
                float hi = deHp.process(y);
                float ah = Math.abs(hi), aa = Math.abs(y);
                deEnvHi += (ah - deEnvHi) * (ah > deEnvHi ? deA : deR);
                deEnvAll += (aa - deEnvAll) * (aa > deEnvAll ? deA : deR);
                float ratio = deEnvHi / (deEnvAll + 1e-6f);
                float gt = ratio > 0.3f ? Math.max(0.3f, 0.3f / ratio) : 1f;
                deG += (gt - deG) * (gt < deG ? 0.02f : 0.002f);
                y += hi * (deG - 1f);
            }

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
                float in = revHp.process(pre[preIdx]) * 0.09f;
                pre[preIdx] = y;
                preIdx = (preIdx + 1) % pre.length;
                float sum = 0;
                float fb = 0.80f + 0.06f * rev;   // mehr Hall = laengerer Nachklang
                for (int i = 0; i < comb.length; i++) {
                    float[] b = comb[i];
                    int idx = combIdx[i];
                    float o = b[idx];
                    combLp[i] = o * 0.62f + combLp[i] * 0.38f;   // weicher, weniger metallisch
                    b[idx] = in + combLp[i] * fb;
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
        volatile int sr = 48000;
        // Probe-Aufnahme: rohes Mikro-Signal mitschreiben
        volatile float[] rec;
        volatile int recLen;
        volatile boolean recOn;

        Audio(Settings s) { this.s = s; }

        /**
         * Eine Aufnahme komplett mit Autotune berechnen (wie im Studio: erst aufnehmen, dann anhoeren).
         * Bei Auto-Tonart wird die Tonart vorher aus der ganzen Aufnahme bestimmt - dann stimmt sie ab der ersten Sekunde.
         */
        static float[] render(int sr, Settings live, float[] raw) {
            Settings t = live.copy();
            t.collecting = false;
            if (t.autoKey) {
                Settings probe = t.copy();
                probe.autoKey = false; probe.key = 0; probe.scale = 0;
                probe.rev = probe.echo = probe.dbl = probe.air = probe.comp = 0; probe.harmLvl = 0;
                Arrays.fill(probe.pcHist, 0f);
                probe.collecting = true;
                Engine pe = new Engine(sr, probe);
                float[] blk = new float[BLOCK];
                for (int i = 0; i + BLOCK <= raw.length; i += BLOCK) {
                    System.arraycopy(raw, i, blk, 0, BLOCK);
                    pe.process(blk, BLOCK);
                }
                float total = 0;
                for (float v : probe.pcHist) total += v;
                if (total > 1.5f) {
                    int[] k = detectKey(probe.pcHist);
                    t.autoKey = false; t.key = k[0]; t.scale = k[1];
                    t.akKey = k[0]; t.akScale = k[1]; t.akConf = k[2];
                }
            }
            Engine e = new Engine(sr, t);
            int pad = e.latency + sr; // Nachhall ausklingen lassen
            int total = ((raw.length + pad) / BLOCK + 1) * BLOCK;
            float[] y = new float[total];
            float[] blk = new float[BLOCK];
            for (int i = 0; i < total; i += BLOCK) {
                for (int j = 0; j < BLOCK; j++) blk[j] = i + j < raw.length ? raw[i + j] : 0f;
                e.process(blk, BLOCK);
                System.arraycopy(blk, 0, y, i, BLOCK);
            }
            float[] out = Arrays.copyOfRange(y, e.latency, Math.min(total, e.latency + raw.length + sr / 2));
            renderedKey = t.autoKey ? -1 : (live.autoKey ? t.key : -1);
            renderedScale = t.scale;
            return out;
        }
        static volatile int renderedKey = -1, renderedScale = 0;

        /** Auf gleiche Lautheit bringen, damit "Original" und "Mit Autotune" fair verglichen werden. */
        static float[] normalize(float[] x) {
            double sum = 0;
            float peak = 1e-6f;
            int cnt = 0;
            for (float v : x) { float a = Math.abs(v); peak = Math.max(peak, a); if (a > 0.003f) { sum += v * v; cnt++; } }
            double rms = cnt > 0 ? Math.sqrt(sum / cnt) : 1e-6;
            float g = (float) Math.min(0.14 / Math.max(rms, 1e-6), 0.95 / peak);
            float[] y = new float[x.length];
            for (int i = 0; i < x.length; i++) y[i] = x[i] * g;
            return y;
        }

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
                    float[] rb = rec;
                    if (recOn && rb != null) {
                        int pos = recLen, c = Math.min(BLOCK, rb.length - pos);
                        if (c > 0) { System.arraycopy(x, 0, rb, pos, c); recLen = pos + c; }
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
    JToggleButton normalBtn, ultraBtn, hardBtn;
    JLabel modeInfo;
    JButton keyBtn, checkBtn;
    JCheckBox autoCheck, autoKeyCheck;
    // Probe-Aufnahme
    JButton recBtn, playBtn, origBtn, wavBtn;
    JLabel recInfo;
    float[] recorded;
    int recSr = 48000;
    boolean recording = false;
    volatile boolean playing = false;
    javax.swing.Timer recTimer;
    static final int REC_MAX_SEC = 30;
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
        if (!"6".equals(props.getProperty("cfgVersion"))) {
            // Update: einmalig auf den neuen Song-Sound umstellen (Ultra + Auto-Tonart)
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
            if (p.mode >= 0) props.setProperty("mode", "" + p.mode);
            props.setProperty("autoKey", "true");
            props.setProperty("cfgVersion", "6");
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
        hardBtn = new JToggleButton("⚡ HARD-TUNE");
        for (JToggleButton b : List.of(normalBtn, ultraBtn, hardBtn)) {
            b.setFont(new Font("Segoe UI Symbol", Font.BOLD, 15));
            b.setPreferredSize(new Dimension(150, 38));
        }
        normalBtn.setToolTipText("Autotune hoerbar, aber nicht uebertrieben - du stellst alles mit den Reglern ein");
        ultraBtn.setToolTipText("Jeder gehaltene Ton wird praktisch perfekt getroffen, Uebergaenge bleiben natuerlich");
        ButtonGroup bg = new ButtonGroup();
        bg.add(normalBtn);
        bg.add(ultraBtn);
        bg.add(hardBtn);
        hardBtn.setToolTipText("Der typische Live-Autotune-Sound: jeder Ton rastet sofort ein, auch beim Gleiten");
        hardBtn.addActionListener(e -> setMode(2));
        normalBtn.addActionListener(e -> setMode(0));
        ultraBtn.addActionListener(e -> setMode(1));
        JPanel mb = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        mb.setOpaque(false);
        mb.add(normalBtn);
        mb.add(ultraBtn);
        mb.add(hardBtn);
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

        // --- Probe-Aufnahme: aufnehmen, dann anhoeren (so wie in den Autotune-Videos)
        JPanel rp = section("Probe-Aufnahme - so klingst du wirklich");
        c = gbc();
        recBtn = new JButton();
        playBtn = new JButton();
        origBtn = new JButton();
        wavBtn = new JButton("Als WAV speichern");
        for (JButton b : List.of(recBtn, playBtn, origBtn)) b.setFont(new Font("Segoe UI Symbol", Font.BOLD, 13));
        recBtn.setToolTipText("Bis zu " + REC_MAX_SEC + " Sekunden singen, dann nochmal druecken");
        playBtn.setToolTipText("Deine Aufnahme mit den aktuellen Einstellungen anhoeren - Vorlage wechseln und nochmal druecken zum Vergleichen");
        origBtn.setToolTipText("Deine Aufnahme ohne Autotune anhoeren (gleich laut, zum fairen Vergleich)");
        wavBtn.setToolTipText("Aufnahme mit Autotune als WAV-Datei speichern (z.B. zum Verschicken)");
        recBtn.addActionListener(e -> toggleRecording());
        playBtn.addActionListener(e -> playRecording(true));
        origBtn.addActionListener(e -> playRecording(false));
        wavBtn.addActionListener(e -> saveWav());
        JPanel rb = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        rb.setOpaque(false);
        rb.add(recBtn);
        rb.add(playBtn);
        rb.add(origBtn);
        rb.add(wavBtn);
        c.gridx = 0; c.weightx = 1; rp.add(rb, c); c.gridy++;
        recInfo = new JLabel();
        recInfo.setForeground(new Color(180, 180, 200));
        c.gridx = 0; rp.add(recInfo, c); c.gridy++;
        JLabel recHint = new JLabel("<html><div style='width:540px'>Tipp: Live-Mithoeren hat immer etwas Verzoegerung - dadurch klingt die "
                + "eigene Stimme komisch. Zum Beurteilen: <b>Aufnehmen</b> (Test aus), dann <b>Mit Autotune</b> anhoeren. "
                + "Du kannst danach Vorlagen wechseln und dieselbe Aufnahme nochmal anhoeren.</div></html>");
        recHint.setForeground(new Color(150, 150, 170));
        c.gridx = 0; rp.add(recHint, c); c.gridy++;
        root.add(rp);
        root.add(Box.createVerticalStrut(8));
        recTimer = new javax.swing.Timer(200, e -> updateRecUi());
        recTimer.start();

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
        autoKeyCheck = new JCheckBox("Auto-Tonart");
        autoKeyCheck.setOpaque(false);
        autoKeyCheck.setToolTipText("Das Programm hoert beim Singen zu und stellt die Tonart selbst ein (wie ein Produzent). "
                + "Die ersten paar Sekunden wird chromatisch korrigiert.");
        autoKeyCheck.addActionListener(e -> {
            settings.autoKey = autoKeyCheck.isSelected();
            settings.akKey = -1;
            updateKeyUi();
            saveProps();
        });
        ks.add(autoKeyCheck);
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
        autoKeyCheck.setSelected(Boolean.parseBoolean(props.getProperty("autoKey", "true")));
        String pname = props.getProperty("preset");
        for (int i = 0; i < presetBox.getItemCount(); i++)
            if (presetBox.getItemAt(i).name.equals(pname)) presetBox.setSelectedIndex(i);
        loading = false;
        pushAll();
        updateButtons();
        updateRecUi();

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
        boolean want = live || testing || keyListening || recording;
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

    // ---------------- Auto-Tonart-Anzeige ----------------
    void updateKeyUi() {
        if (autoKeyCheck == null) return;
        boolean auto = autoKeyCheck.isSelected();
        keyBox.setEnabled(!auto);
        scaleBox.setEnabled(!auto);
        String txt = "Auto-Tonart";
        if (auto) txt += settings.akKey >= 0 ? ": " + keyName(settings.akKey, settings.akScale) : " (hoert zu ...)";
        if (!txt.equals(autoKeyCheck.getText())) autoKeyCheck.setText(txt);
    }

    // ---------------- Probe-Aufnahme ----------------
    void toggleRecording() {
        if (recording) { stopRecording(); return; }
        playing = false;
        audio.rec = new float[48000 * REC_MAX_SEC];
        audio.recLen = 0;
        recording = true;
        sync();
        if (!audio.running) { recording = false; audio.recOn = false; return; }
        recSr = audio.sr;
        audio.recOn = true;
        status.setText("Aufnahme laeuft - sing jetzt! Zum Beenden nochmal druecken.");
        updateRecUi();
    }

    void stopRecording() {
        audio.recOn = false;
        recording = false;
        float[] r = audio.rec;
        int n = audio.recLen;
        audio.rec = null;
        sync();
        if (r != null && n > recSr / 2) {
            recorded = Arrays.copyOf(r, n);
            status.setText(String.format("Aufnahme fertig (%.1f s). Druecke \"Mit Autotune\" zum Anhoeren.", n / (float) recSr));
        } else {
            status.setText("Aufnahme war zu kurz - mindestens eine halbe Sekunde singen.");
        }
        updateRecUi();
    }

    void updateRecUi() {
        if (recBtn == null) return;
        updateKeyUi();
        if (recording && audio.recLen >= (audio.rec != null ? audio.rec.length : 0) - BLOCK) stopRecording();
        recBtn.setText(recording ? "■  Aufnahme stoppen" : "●  Aufnehmen");
        recBtn.setForeground(recording ? new Color(248, 113, 113) : FG);
        boolean has = recorded != null && !recording;
        playBtn.setEnabled(has);
        origBtn.setEnabled(has);
        wavBtn.setEnabled(has);
        playBtn.setText(playing && playingWet ? "■  Stopp" : "▶  Mit Autotune");
        origBtn.setText(playing && !playingWet ? "■  Stopp" : "▶  Original");
        String info;
        if (recording) info = String.format("● Aufnahme: %.1f s von %d s", audio.recLen / (float) recSr, REC_MAX_SEC);
        else if (recorded != null) info = String.format("Aufnahme: %.1f s", recorded.length / (float) recSr)
                + (Audio.renderedKey >= 0 && playingInfo != null ? "  -  " + playingInfo : "");
        else info = "Noch keine Aufnahme.";
        if (!info.equals(recInfo.getText())) recInfo.setText(info);
    }

    boolean playingWet = false;
    String playingInfo = null;

    void playRecording(boolean wet) {
        if (playing) {
            boolean same = playingWet == wet;
            playing = false;
            if (same) { updateRecUi(); return; }
            try { Thread.sleep(80); } catch (InterruptedException ignored) { }
        }
        float[] raw = recorded;
        if (raw == null) return;
        Settings snap = settings.copy();
        Mixer.Info dev = monInfo();
        int sr = recSr;
        playing = true;
        playingWet = wet;
        updateRecUi();
        status.setText(wet ? "Berechne Autotune ..." : "Spiele Original ...");
        new Thread(() -> {
            String err = null;
            SourceDataLine line = null;
            try {
                float[] y = wet ? Audio.render(sr, snap, raw) : raw;
                y = Audio.normalize(y);
                if (wet && Audio.renderedKey >= 0) playingInfo = "Tonart erkannt: " + keyName(Audio.renderedKey, Audio.renderedScale);
                final String msg = wet ? "Spiele mit Autotune" + (playingInfo != null && Audio.renderedKey >= 0 ? " (" + playingInfo + ")" : "") + " ..." : "Spiele Original ...";
                SwingUtilities.invokeLater(() -> status.setText(msg));
                AudioFormat fmt = new AudioFormat(sr, 16, 1, true, false);
                line = dev != null ? Audio.openLine(dev, SourceDataLine.class, sr, 8192) : AudioSystem.getSourceDataLine(fmt);
                if (dev == null) line.open(fmt, 8192 * 2);
                line.start();
                int ch = line.getFormat().getChannels();
                byte[] b = new byte[BLOCK * ch * 2];
                float[] blk = new float[BLOCK];
                for (int i = 0; i < y.length && playing; i += BLOCK) {
                    Arrays.fill(blk, 0f);
                    System.arraycopy(y, i, blk, 0, Math.min(BLOCK, y.length - i));
                    Audio.pack(blk, b, ch);
                    line.write(b, 0, b.length);
                }
                if (playing) line.drain();
            } catch (Exception ex) {
                err = ex.getMessage();
            } finally {
                if (line != null) { try { line.stop(); line.close(); } catch (Exception ignored) { } }
            }
            final String e2 = err;
            SwingUtilities.invokeLater(() -> {
                if (playingWet == wet) playing = false;
                if (e2 != null) status.setText("<html><font color='#f87171'>Abspielen fehlgeschlagen:</font> " + e2 + "</html>");
                else status.setText("Fertig. Vorlage wechseln und nochmal \"Mit Autotune\" druecken zum Vergleichen.");
                updateRecUi();
            });
        }, "probe-wiedergabe").start();
    }

    void saveWav() {
        float[] raw = recorded;
        if (raw == null) return;
        JFileChooser fc = new JFileChooser();
        File desk = new File(System.getProperty("user.home"), "Desktop");
        fc.setSelectedFile(new File(desk.isDirectory() ? desk : new File(System.getProperty("user.home")), "autotune-aufnahme.wav"));
        if (fc.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (!f.getName().toLowerCase().endsWith(".wav")) f = new File(f.getParentFile(), f.getName() + ".wav");
        try {
            writeWav(f, Audio.normalize(Audio.render(recSr, settings.copy(), raw)), recSr);
            status.setText("Gespeichert: " + f.getName());
        } catch (Exception ex) {
            status.setText("<html><font color='#f87171'>Speichern fehlgeschlagen:</font> " + ex.getMessage() + "</html>");
        }
    }

    static void writeWav(File f, float[] y, int sr) throws IOException {
        byte[] b = new byte[y.length * 2];
        for (int i = 0; i < y.length; i++) {
            int v = Math.round(Math.max(-1f, Math.min(1f, y[i])) * 32767f);
            b[2 * i] = (byte) v;
            b[2 * i + 1] = (byte) (v >> 8);
        }
        AudioFormat fmt = new AudioFormat(sr, 16, 1, true, false);
        try (AudioInputStream ais = new AudioInputStream(new ByteArrayInputStream(b), fmt, y.length)) {
            AudioSystem.write(ais, AudioFileFormat.Type.WAVE, f);
        }
    }

    void toggleKeyDetect() {
        if (keyListening) { finishKey(); return; }
        if (autoKeyCheck != null && autoKeyCheck.isSelected()) {
            autoKeyCheck.setSelected(false);
            settings.autoKey = false;
            updateKeyUi();
        }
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
        boolean auto = m == 1 || m == 2;
        normalBtn.setSelected(m == 0);
        ultraBtn.setSelected(m == 1);
        hardBtn.setSelected(m == 2);
        retune.setEnabled(!auto);
        soft.setEnabled(!auto);
        strength.setEnabled(!auto);
        modeInfo.setText(m == 2
                ? "<html><div style='width:240px'><b>HARD-TUNE:</b> der klassische Live-Autotune-Sound - jeder Ton springt sofort perfekt auf den naechsten.</html>"
                : m == 1
                ? "<html><div style='width:240px'><b>ULTRA:</b> jeder gehaltene Ton sitzt praktisch perfekt, Uebergaenge bleiben natuerlich.</html>"
                : "<html><div style='width:240px'><b>Normal:</b> Autotune hoerbar, aber nicht uebertrieben. Mit den Reglern feinjustierbar.</html>");
    }

    void pushAll() {
        if (autoKeyCheck != null) settings.autoKey = autoKeyCheck.isSelected();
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
                && p.rev == revS.get() && p.echo == echoS.get() && p.dbl == dblS.get() && p.air == airS.get() && p.comp == compS.get()
                && (p.mode < 0 || p.mode == settings.mode);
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
        if (p.mode >= 0) setModeUi(p.mode);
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
                .voice(formS.get(), harmBox.getSelectedIndex(), harmLvlS.get()).mode(settings.mode);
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
        if (autoKeyCheck != null) props.setProperty("autoKey", "" + autoKeyCheck.isSelected());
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

    /** Staerkster Wert im Bereich +-20 Cent (Chorstimmen sind absichtlich leicht verstimmt, wie echte Saenger). */
    static double magBand(float[] x, int from, int sr, double freq) {
        double best = 0;
        for (int c = -20; c <= 20; c += 4) best = Math.max(best, mag(x, from, sr, freq * Math.pow(2, c / 1200.0)));
        return best;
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
        // HARD-TUNE: langsames Gleiten C4 -> D4 wird zu Treppenstufen (immer auf einem Halbton)
        {
            s.mode = 2;
            double[] f = new double[len];
            for (int i = 0; i < len; i++) {
                double t = (double) i / sr;
                double semi = t < 0.5 ? 0 : t < 0.9 ? 3 * (t - 0.5) / 0.4 : 3;
                f[i] = 261.63 * Math.pow(2, semi / 12);
            }
            float[] x = voice(sr, f, len);
            int ultraBetween = 0;
            for (int mode : new int[]{1, 2}) {
                s.mode = mode;
                Engine e = new Engine(sr, s);
                float[] y = run(e, x);
                int between = 0, cnt = 0;
                for (int p = (int) (0.5 * sr) + e.latency; p + 1536 <= (int) (0.9 * sr) + e.latency; p += 240) {
                    float of = measure(e, y, p, 1536);
                    if (of <= 0) continue;
                    double m = 69 + 12 * Math.log(of / 440.0) / Math.log(2);
                    cnt++;
                    if (Math.abs(m - Math.round(m)) > 0.2) between++;
                }
                if (mode == 1) ultraBetween = between * 100 / Math.max(1, cnt);
                boolean pass = mode == 2 ? between * 100 / Math.max(1, cnt) < ultraBetween : true;
                ok &= pass;
                System.out.printf("%-34s -> %d von %d Messpunkten zwischen zwei Toenen  %s%n",
                        (mode == 2 ? "HARD-TUNE" : "ULTRA") + ": schnelles Gleiten C4 -> D#4", between, cnt, mode == 2 ? (pass ? "OK" : "FEHLER") : "(zum Vergleich)");
            }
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
            s.mode = Math.max(0, p.mode);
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
            s.retuneMs = 0; s.strength = 1; s.soft = 0.5f; s.gateDb = -50; s.mode = 0;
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
                t.formant = p.formant / 100f; t.harm = p.harm; t.harmLvl = p.harmLvl / 100f; t.mode = Math.max(0, p.mode);
                t.outGain = 1.7f; // hoch eingestellter Ausgang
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

        // Echte Stimmen sind rauschig/hauchig: Tonerkennung darf mitten im Ton nicht aussetzen
        {
            s.mode = 1;
            double[] f = new double[len];
            Arrays.fill(f, 452);
            float[] x = voice(sr, f, len);
            Random rnd = new Random(7);
            for (int i = 0; i < len; i++) x[i] += (float) (rnd.nextGaussian() * 0.06); // ca. 12 dB Rauschabstand
            Engine e = new Engine(sr, s);
            float[] y = new float[len];
            float[] blk = new float[BLOCK];
            int blocks = 0, unv = 0;
            for (int i = 0; i + BLOCK <= len; i += BLOCK) {
                System.arraycopy(x, i, blk, 0, BLOCK);
                e.process(blk, BLOCK);
                System.arraycopy(blk, 0, y, i, BLOCK);
                if (i > sr / 4) { blocks++; if (!e.curVoiced) unv++; }
            }
            double worst = 0;
            for (int p = len / 3; p + 4096 <= len; p += sr / 8) {
                float of = measure(e, y, p, 4096);
                worst = Math.max(worst, of > 0 ? Math.abs(1200 * Math.log(of / 440.0) / Math.log(2)) : 999);
            }
            boolean pass = unv * 100.0 / blocks < 3 && worst < 15;
            ok &= pass;
            System.out.printf("%-34s -> %.1f %% Aussetzer, schlechteste Stelle %.1f Cent  %s%n",
                    "Rauschige Stimme (452 Hz)", unv * 100.0 / blocks, worst, pass ? "OK" : "FEHLER");
            s.mode = 0;
        }

        // Chor passend zur Tonart: in C-Dur ueber E4 ist die Terz G4 (nicht G#4)
        {
            s.scale = 1; s.key = 0; s.harm = 6; s.harmLvl = 0.6f;
            double[] f = new double[len];
            Arrays.fill(f, 329.63);
            Engine e = new Engine(sr, s);
            float[] y = run(e, voice(sr, f, len));
            double g = mag(y, len - 8192, sr, 392.0), gis = mag(y, len - 8192, sr, 415.3), main = mag(y, len - 8192, sr, 329.63);
            boolean pass = g / main > 0.2 && g > 3 * gis;
            ok &= pass;
            System.out.printf("%-34s -> G4 %.2f / G#4 %.2f (relativ zum Hauptton)  %s%n",
                    "Chor in C-Dur ueber E4", g / main, gis / main, pass ? "OK" : "FEHLER");
            s.scale = 0; s.harm = 0; s.harmLvl = 0;
        }

        // Auto-Tonart live + Probe-Aufnahme: Melodie in A-Moll, schief gesungen
        {
            int[] notes = {69, 72, 76, 69, 67, 64, 62, 60, 59, 57, 64, 69, 72, 71, 69};
            int noteLen = (int) (sr * 0.55), gap = sr / 10;
            int total = notes.length * (noteLen + gap);
            double[] f = new double[total];
            float[] amp = new float[total];
            for (int n = 0; n < notes.length; n++)
                for (int i = 0; i < noteLen; i++) {
                    int at = n * (noteLen + gap) + i;
                    f[at] = 440 * Math.pow(2, (notes[n] - 69 + ((n * 37) % 41 - 20) / 100.0) / 12);
                    amp[at] = 1f;
                }
            for (int i = 0; i < total; i++) if (f[i] == 0) f[i] = 200;
            float[] x = voice(sr, f, total);
            for (int i = 0; i < total; i++) x[i] *= amp[i];

            Settings t = new Settings();
            t.autoKey = true; t.mode = 1;
            Engine e = new Engine(sr, t);
            run(e, x);
            boolean liveOk = t.akKey >= 0 && Engine.sameNotes(t.akKey, t.akScale, 9, 2);
            ok &= liveOk;
            System.out.printf("%-34s -> %s (Sicherheit %d %%)  %s%n", "Auto-Tonart live (A-Moll-Melodie)",
                    t.akKey >= 0 ? keyName(t.akKey, t.akScale) : "nichts", t.akConf, liveOk ? "OK" : "FEHLER");

            Settings u = new Settings();
            u.autoKey = true; u.mode = 1;
            float[] y = Audio.render(sr, u, x);
            boolean keyOk = Audio.renderedKey >= 0 && Engine.sameNotes(Audio.renderedKey, Audio.renderedScale, 9, 2);
            // erste Note (A4, 20 Cent zu tief gesungen) muss schon ab Beginn sauber sitzen
            float of = measure(new Engine(sr, u), y, noteLen / 3, 4096);
            double c = 1200 * Math.log(of / 440.0) / Math.log(2);
            boolean pass = keyOk && Math.abs(c) < 15 && Math.abs(y.length - (x.length + sr / 2)) <= BLOCK * 2;
            ok &= pass;
            System.out.printf("%-34s -> Tonart %s, erste Note %+.1f Cent, Laenge %.2f s  %s%n", "Probe-Aufnahme berechnen",
                    Audio.renderedKey >= 0 ? keyName(Audio.renderedKey, Audio.renderedScale) : "-", c, y.length / (double) sr, pass ? "OK" : "FEHLER");
        }

        // Perfekte Harmonie in C-Dur ueber E4: Terz G4, Quinte H4, Oktave tief E3 - alle passend zur Tonart
        {
            s.scale = 1; s.key = 0; s.harm = 8; s.harmLvl = 0.4f; s.mode = 1;
            double[] f = new double[len];
            Arrays.fill(f, 329.63);
            Engine e = new Engine(sr, s);
            float[] y = run(e, voice(sr, f, len));
            int at = len - 8192;
            double main = magBand(y, at, sr, 329.63), g = magBand(y, at, sr, 392.0), h = magBand(y, at, sr, 493.88), lo = magBand(y, at, sr, 164.81);
            double gis = magBand(y, at, sr, 415.3), peak = 0;
            for (int i = len / 2; i < len; i++) peak = Math.max(peak, Math.abs(y[i]));
            boolean pass = g / main > 0.15 && h / main > 0.1 && lo / main > 0.08 && gis < g / 3 && peak < 0.99;
            ok &= pass;
            System.out.printf("%-34s -> Terz %.2f, Quinte %.2f, Oktave tief %.2f (G#: %.2f), Spitze %.2f  %s%n",
                    "Perfekte Harmonie (C-Dur, E4)", g / main, h / main, lo / main, gis / main, peak, pass ? "OK" : "FEHLER");
            // Terz drunter in C-Dur unter E4 = C4
            s.harm = 9;
            Engine e2 = new Engine(sr, s);
            float[] y2 = run(e2, voice(sr, f, len));
            double c4 = mag(y2, at, sr, 261.63), cis = mag(y2, at, sr, 277.18), m2 = mag(y2, at, sr, 329.63);
            boolean pass2 = c4 / m2 > 0.15 && c4 > 3 * cis;
            ok &= pass2;
            System.out.printf("%-34s -> C4 %.2f / C#4 %.2f  %s%n", "Terz tief in C-Dur unter E4", c4 / m2, cis / m2, pass2 ? "OK" : "FEHLER");
            s.scale = 0; s.harm = 0; s.harmLvl = 0; s.mode = 0;
        }

        // De-Esser: scharfe S-Laute werden leiser, der Gesang nicht
        {
            Settings t = new Settings();
            t.comp = 0.5f; t.air = 0.5f;
            Fx fx = new Fx(sr, t);
            Random rnd = new Random(3);
            Biquad hp = new Biquad();
            hp.highpass(sr, 6000, 0.707);
            double inS = 0, outS = 0;
            for (int i = 0; i < sr / 2; i++) {
                float v = (float) (0.25 * Math.sin(2 * Math.PI * 220 * i / sr));
                float sib = i > sr / 4 ? hp.process((float) (rnd.nextGaussian() * 0.3)) : 0f;
                float o = fx.process(v + sib);
                if (i > sr / 4 + sr / 20) { inS += sib * sib; outS += o * o; }
            }
            double ratioDb = 10 * Math.log10(outS / inS);
            boolean pass = ratioDb < 0;
            ok &= pass;
            System.out.printf("%-34s -> S-Laute/Gesang-Mix %+.1f dB gegenueber Eingang  %s%n", "De-Esser", ratioDb, pass ? "OK" : "FEHLER");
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
