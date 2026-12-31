package envisionz.himmel.auszug;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Macht aus Dateien des Deutschen Wetterdienstes die kleinen Dateien, die neben der Wetterseite liegen (NEU 2026-12-30,
 * Wetterseite mit vorbereiteten Daten): je Ort das Wetter jetzt und die nächsten Stunden, dazu einen Regenradarfilm für ganz Deutschland.
 *
 * <p>Das Programm steht für sich: eine Datei, nur das JDK. Es läuft auch im Repo der Website, wo es vom Rest des Frameworks
 * nichts gibt. Es holt nichts aus dem Netz; das macht das Skript {@code wetter-stuendlich.sh} mit curl. Dass es dasselbe liest
 * wie die Leser des Frameworks, prüft die {@code Wetterauszugprobe}.
 *
 * <pre>
 * java -cp … envisionz.himmel.auszug.Wetterauszug -roh:ORDNER -orte:DATEI -ziel:ORDNER -zeit:UNIXZEIT
 * </pre>
 * Im Ordner {@code -roh} liegen {@code radar.tar} (der jüngste Verbund RV), {@code radar-10.tar} bis {@code radar-60.tar}
 * (die Anfänge der Verbünde 10 bis 60 Minuten davor), je Vorhersagestation {@code <kennung>.kmz} (MOSMIX_L) und je Messstation
 * {@code <kennung>.csv}. Was fehlt oder kaputt ist, wird gemeldet und ausgelassen. Rückgabe 0 geschrieben, 1 nichts zu
 * schreiben, 2 falscher Aufruf.
 */
public final class Wetterauszug {

    /** Datei, die sagt, was da ist und von wann es ist. */
    public static final String STAND = "wetter-stand.txt";
    /** Erste Zeile der Standdatei. */
    public static final String STANDZEILE = "wetterauszug 1";
    /** Datei mit dem Radarfilm. */
    public static final String RADAR = "wetter-radar.txt";
    /** Name des Radarfilms in der Standdatei. */
    public static final String RADARNAME = "radar";
    /** Erste Zeile der Radardatei. */
    public static final String RADARZEILE = "radarauszug 1";
    /** Erste Zeile einer Ortsdatei. */
    public static final String ORTSZEILE = "wetterort 1";
    /** So viele Zellen des Verbunds fallen je Richtung zu einer zusammen (4 km). */
    static final int RASTER = 4;
    /** So viele der zusammengefassten Zellen müssen eine Stufe erreichen, damit sie gilt: ein Viertel. */
    static final int VIERTEL = RASTER * RASTER / 4;
    /** Stufe „hier misst kein Radar“. */
    static final byte KEIN_RADAR = 9;
    /** Grenzen der Stufen 1 bis 8 in mm/h. */
    private static final double[] GRENZEN = {0.1, 0.5, 1, 2, 5, 10, 20, 50};
    /** Schritt des Films in s. */
    private static final int SCHRITT = 600;
    /** So viele Stunden ab dem Beginn des Tages (UTC) stehen in einer Ortsdatei. */
    private static final int STUNDEN = 72;
    /** Größte entpackte Vorhersagedatei. */
    private static final int KML_MAX = 64 << 20;
    /** Größte Datei in einem Radarverbund. */
    private static final int ODIM_MAX = 64 << 20;
    private static final int BREITE = 1100, HOEHE = 1200;

    private Wetterauszug() { }

    /**
     * Einstieg.
     *
     * @param args siehe Klassenkommentar
     * @throws IOException wenn sich Ortsliste oder Zielordner nicht benutzen lassen
     */
    public static void main(String[] args) throws IOException {
        System.exit(lauf(args, System.out));
    }

    /**
     * Führt das Programm aus.
     *
     * @param args siehe Klassenkommentar
     * @param aus  Meldungen
     * @return 0 geschrieben, 1 nichts zu schreiben, 2 falscher Aufruf
     * @throws IOException wenn sich Ortsliste oder Zielordner nicht benutzen lassen
     */
    public static int lauf(String[] args, PrintStream aus) throws IOException {
        Map<String, String> w = new LinkedHashMap<>();
        for (String a : args) {
            int i = a.indexOf(':');
            if (a.startsWith("-") && i > 1 && i + 1 < a.length()) w.put(a.substring(1, i), a.substring(i + 1));
        }
        if (args.length != 4 || !w.keySet().equals(java.util.Set.of("roh", "orte", "ziel", "zeit")) || !w.get("zeit").matches("[0-9]{10}")
                || !Files.isDirectory(Path.of(w.get("roh"))) || !Files.isDirectory(Path.of(w.get("ziel")))) {
            aus.println("Aufruf: envisionz.himmel.auszug.Wetterauszug -roh:ORDNER -orte:DATEI -ziel:ORDNER -zeit:UNIXZEIT");
            return 2;
        }
        return schreibe(Path.of(w.get("roh")), orte(Files.readString(Path.of(w.get("orte")))), Path.of(w.get("ziel")),
            Long.parseLong(w.get("zeit")), aus) ? 0 : 1;
    }

    static boolean schreibe(Path roh, List<Ort> orte, Path ziel, long zeit, PrintStream aus) throws IOException {
        Map<String, Long> stand = new LinkedHashMap<>();
        try {
            String r = radar(roh);
            lege(ziel.resolve(RADAR), r);
            stand.put(RADARNAME, zeit);
            aus.println("Radar: " + r.length() / 1024 + " kB");
        } catch (IOException | RuntimeException e) {
            aus.println("Radar fehlt: " + e.getMessage());
        }
        for (Ort o : orte) {
            try {
                lege(ziel.resolve("wetter-" + o.vorhersage() + ".txt"), ort(o, roh, zeit, aus));
                stand.put(o.vorhersage(), zeit);
            } catch (IOException | RuntimeException e) {
                aus.println(o.name() + " fehlt: " + e.getMessage());
            }
        }
        if (stand.isEmpty()) {
            aus.println("Nichts geschrieben.");
            return false;
        }
        StringBuilder b = new StringBuilder(STANDZEILE).append('\n');
        for (Map.Entry<String, Long> e : stand.entrySet()) b.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        lege(ziel.resolve(STAND), b.toString());   // zuletzt: sie nennt nur, was schon da ist
        aus.println(stand.size() + " Einträge in " + STAND);
        return true;
    }

    private static void lege(Path ziel, String text) throws IOException {
        Path neben = ziel.resolveSibling(ziel.getFileName() + ".neu");
        Files.writeString(neben, text, StandardCharsets.UTF_8);
        Files.move(neben, ziel, StandardCopyOption.REPLACE_EXISTING);
    }

    // ── Orte ────────────────────────────────────────────────────────────────

    /** Ein Ort der Liste. */
    record Ort(String name, double breite, double laenge, String vorhersage, String messung, String messort, int entfernung) { }

    static List<Ort> orte(String text) {
        List<Ort> l = new ArrayList<>();
        for (String z : text.split("\r?\n")) {
            if (z.isBlank() || z.startsWith("#")) continue;
            String[] f = z.split(";", -1);
            if (f.length != 7 || !f[3].matches("[0-9]{5}") || !f[4].matches("[0-9]{5}")) throw new IllegalArgumentException("Ortsliste: " + z);
            l.add(new Ort(f[0], Double.parseDouble(f[1]), Double.parseDouble(f[2]), f[3], f[4], f[5], Integer.parseInt(f[6])));
        }
        return l;
    }

    /** Die Ortsdatei: Kennzeile, Zeit des Abrufs (Unixzeit in s), Wetter jetzt, Stunden — die beiden letzten in den Feldern, die der Leser der Seite kennt. */
    private static String ort(Ort o, Path roh, long zeit, PrintStream aus) throws IOException {
        Vorhersage v = vorhersage(Files.readAllBytes(roh.resolve(o.vorhersage() + ".kmz")), o.vorhersage());
        TreeMap<Long, Map<String, Double>> m = new TreeMap<>();
        try {
            m = messungen(Files.readAllBytes(roh.resolve(o.messung() + ".csv")), o.messung());
        } catch (IOException | RuntimeException e) {
            aus.println(o.name() + " ohne Messung: " + e.getMessage());
        }
        return ORTSZEILE + "\n" + zeit + "\n" + jetzt(o, m, zeit) + "\n" + stunden(m, v, zeit) + "\n";
    }

    private static String jetzt(Ort o, TreeMap<Long, Map<String, Double>> m, long zeit) {
        for (Map.Entry<Long, Map<String, Double>> e : m.descendingMap().entrySet()) {
            Map<String, Double> w = e.getValue();
            if (e.getKey() > zeit || !w.containsKey("dry_bulb_temperature_at_2_meter_above_ground")) continue;
            Json j = new Json().zahl("source_id", 1.0, 0).text("timestamp", iso(e.getKey()));
            j.zahl("temperature", w.get("dry_bulb_temperature_at_2_meter_above_ground"), 1);
            j.zahl("dew_point", w.get("dew_point_temperature_at_2_meter_above_ground"), 1);
            j.zahl("relative_humidity", w.get("relative_humidity"), 0);
            j.zahl("pressure_msl", w.get("pressure_reduced_to_mean_sea_level"), 1);
            j.zahl("wind_speed_10", w.get("mean_wind_speed_during last_10_min_at_10_meters_above_ground"), 1);
            j.zahl("wind_direction_10", w.get("mean_wind_direction_during_last_10 min_at_10_meters_above_ground"), 0);
            j.zahl("wind_gust_speed_10", w.get("maximum_wind_speed_last_hour"), 1);
            j.zahl("cloud_cover", w.get("cloud_cover_total"), 0);
            Double sicht = w.get("horizontal_visibility");
            j.zahl("visibility", sicht == null ? null : sicht * 1000, 0);
            j.zahl("precipitation_60", w.get("precipitation_amount_last_hour"), 1);
            j.text("condition", lageMessung(w.get("present_weather")));
            Json q = new Json().zahl("id", 1.0, 0).text("station_name", o.messort()).zahl("distance", 1000.0 * o.entfernung(), 0)
                .text("observation_type", "current");
            return "{\"weather\":" + j.ende() + ",\"sources\":[" + q.ende() + "]}";
        }
        return "{}";
    }

    private static String stunden(TreeMap<Long, Map<String, Double>> m, Vorhersage v, long zeit) {
        long von = Math.floorDiv(zeit, 86_400L) * 86_400L, bis = von + STUNDEN * 3600L, gemessen = von - 1;
        StringBuilder b = new StringBuilder("{\"weather\":[");
        for (Map.Entry<Long, Map<String, Double>> e : m.subMap(von, true, Math.min(zeit, bis), true).entrySet()) {
            Map<String, Double> w = e.getValue();
            if (!w.containsKey("dry_bulb_temperature_at_2_meter_above_ground")) continue;
            Json j = new Json().text("timestamp", iso(e.getKey())).zahl("source_id", 1.0, 0);
            j.zahl("temperature", w.get("dry_bulb_temperature_at_2_meter_above_ground"), 1);
            j.zahl("precipitation", w.get("precipitation_amount_last_hour"), 1);
            j.zahl("wind_speed", w.get("mean_wind_speed_during last_10_min_at_10_meters_above_ground"), 0);
            j.zahl("wind_direction", w.get("mean_wind_direction_during_last_10 min_at_10_meters_above_ground"), 0);
            j.text("condition", lageMessung(w.get("present_weather")));
            b.append(gemessen < von ? "" : ",").append(j.ende());
            gemessen = e.getKey();
        }
        boolean erste = gemessen < von;
        for (int i = 0; i < v.zeiten().length; i++) {
            if (v.zeiten()[i] <= gemessen || v.zeiten()[i] < von || v.zeiten()[i] > bis) continue;
            Json j = new Json().text("timestamp", iso(v.zeiten()[i])).zahl("source_id", 2.0, 0);
            j.zahl("temperature", v.wert("TTT", i, 1, -273.15), 1);
            j.zahl("precipitation", v.wert("RR1c", i, 1, 0), 1);
            j.zahl("precipitation_probability", v.wert("wwP", i, 1, 0), 0);
            j.zahl("wind_speed", v.wert("FF", i, 3.6, 0), 0);
            j.zahl("wind_direction", v.wert("DD", i, 1, 0), 0);
            j.text("condition", lageVorhersage(v.wert("ww", i, 1, 0), v.wert("N", i, 1, 0)));
            b.append(erste ? "" : ",").append(j.ende());
            erste = false;
        }
        return b.append("],\"sources\":[{\"id\":1,\"observation_type\":\"current\"},{\"id\":2,\"observation_type\":\"forecast\"}]}").toString();
    }

    /** Lage aus dem Schlüssel {@code present_weather} der Messdateien (Tafel des DWD, 31 Werte). */
    static String lageMessung(Double c) {
        if (c == null) return null;
        int k = (int) Math.round(c);
        if (k >= 26 && k <= 30) return "thunderstorm";
        return switch (k) {
            case 1, 2, 3, 4, 31 -> "dry";
            case 5, 6 -> "fog";
            case 7, 8, 9, 18, 19 -> "rain";
            case 10, 11 -> "freezing";
            case 12, 13, 20, 21 -> "sleet";
            case 14, 15, 16, 17, 22, 23 -> "snow";
            case 24, 25 -> "graupel";
            default -> null;
        };
    }

    /** Lage aus dem Wettercode der Vorhersage (WMO 4677); ohne Niederschlag, Nebel und Gewitter trocken, ohne Angabe nichts. */
    static String lageVorhersage(Double ww, Double bedeckung) {
        if (ww == null) return bedeckung == null ? null : "dry";
        int k = (int) Math.round(ww);
        if (k >= 95) return "thunderstorm";
        if (k == 56 || k == 57 || k == 66 || k == 67) return "freezing";
        if (k == 68 || k == 69 || k == 83 || k == 84) return "sleet";
        if (k >= 70 && k <= 79 || k == 85 || k == 86) return "snow";
        if (k == 87 || k == 88) return "graupel";
        if (k == 89 || k == 90) return "hail";
        if (k >= 50 && k <= 82) return "rain";
        return k >= 45 && k <= 49 ? "fog" : "dry";
    }

    static String iso(long s) {
        return DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT).format(LocalDateTime.ofEpochSecond(s, 0, ZoneOffset.UTC)) + "Z";
    }

    /** Ein flaches JSON-Objekt. */
    private static final class Json {
        private final StringBuilder b = new StringBuilder("{");

        Json zahl(String k, Double w, int stellen) {
            if (w == null || !Double.isFinite(w)) return this;
            name(k);
            String s = String.format(Locale.ROOT, "%." + stellen + "f", w);
            b.append(s.matches("-0(\\.0*)?") ? s.substring(1) : s);
            return this;
        }

        Json text(String k, String w) {
            if (w == null) return this;
            name(k);
            b.append('"').append(w.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            return this;
        }

        private void name(String k) {
            b.append(b.length() > 1 ? "," : "").append('"').append(k).append("\":");
        }

        String ende() {
            return b + "}";
        }
    }

    // ── Messwerte (CSV) ─────────────────────────────────────────────────────

    /** Je Stunde (Unixzeit) die vorhandenen Werte unter ihrem Schlüssel. */
    static TreeMap<Long, Map<String, Double>> messungen(byte[] csv, String station) throws IOException {
        String[] z = new String(csv, StandardCharsets.ISO_8859_1).split("\r?\n");
        String[] k = z[0].split(";", -1);
        if (z.length < 4 || !z[1].startsWith(station + ";")) throw new IOException("keine Messdatei der Station " + station);
        TreeMap<Long, Map<String, Double>> m = new TreeMap<>();
        for (int i = 3; i < z.length; i++) {
            String[] f = z[i].split(";", -1);
            if (f.length != k.length) throw new IOException("Messdatei " + station + ", Zeile " + (i + 1));
            long t = LocalDateTime.parse(f[0].strip() + " " + f[1].strip(), DateTimeFormatter.ofPattern("dd.MM.uu HH:mm", Locale.ROOT)).toEpochSecond(ZoneOffset.UTC);
            Map<String, Double> w = new LinkedHashMap<>();
            for (int s = 2; s < k.length; s++) {
                String v = f[s].strip();
                if (!v.isEmpty() && !v.equals("---")) w.put(k[s].strip(), Double.valueOf(v.replace(',', '.')));
            }
            m.put(t, w);
        }
        return m;
    }

    // ── Vorhersage (KMZ) ────────────────────────────────────────────────────

    /** Zeitschritte und Reihen einer Station. */
    record Vorhersage(long[] zeiten, Map<String, double[]> reihen) {
        Double wert(String element, int i, double faktor, double plus) {
            double[] r = reihen.get(element);
            return r == null || Double.isNaN(r[i]) ? null : r[i] * faktor + plus;
        }
    }

    static Vorhersage vorhersage(byte[] kmz, String station) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(kmz))) {
            ZipEntry e = zip.getNextEntry();
            if (e == null || !e.getName().endsWith(".kml")) throw new IOException("keine Vorhersagedatei");
            byte[] kml = zip.readNBytes(KML_MAX + 1);
            if (kml.length > KML_MAX) throw new IOException("Vorhersagedatei zu groß");
            return kml(kml, station);
        } catch (XMLStreamException e) {
            throw new IOException("Vorhersagedatei: " + e.getMessage(), e);
        }
    }

    private static Vorhersage kml(byte[] kml, String station) throws IOException, XMLStreamException {
        XMLInputFactory f = XMLInputFactory.newInstance();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XMLStreamReader x = f.createXMLStreamReader(new ByteArrayInputStream(kml));
        List<Long> zeiten = new ArrayList<>();
        Map<String, double[]> reihen = new LinkedHashMap<>();
        String element = null;
        boolean hier = false;
        while (x.hasNext()) {
            if (x.next() != XMLStreamConstants.START_ELEMENT) continue;
            switch (x.getLocalName()) {
                case "TimeStep" -> zeiten.add(Instant.parse(x.getElementText().strip()).getEpochSecond());
                case "Placemark" -> hier = false;
                case "name" -> hier = x.getElementText().strip().equals(station);
                case "Forecast" -> element = attribut(x, "elementName");
                case "value" -> {
                    String t = x.getElementText();
                    if (hier && element != null) reihen.put(element, reihe(t, zeiten.size(), element));
                }
                default -> { }
            }
        }
        if (reihen.isEmpty()) throw new IOException("keine Vorhersage für die Station " + station);
        return new Vorhersage(zeiten.stream().mapToLong(Long::longValue).toArray(), reihen);
    }

    private static String attribut(XMLStreamReader x, String name) {
        for (int i = 0; i < x.getAttributeCount(); i++) if (x.getAttributeLocalName(i).equals(name)) return x.getAttributeValue(i);
        return null;
    }

    private static double[] reihe(String t, int n, String element) throws IOException {
        String[] w = t.strip().split("\\s+");
        if (w.length != n) throw new IOException(element + " hat " + w.length + " Werte, " + n + " Zeitschritte");
        double[] r = new double[n];
        for (int i = 0; i < n; i++) r[i] = w[i].equals("-") ? Double.NaN : Double.parseDouble(w[i]);
        return r;
    }

    // ── Radar ───────────────────────────────────────────────────────────────

    /** Ein Radarbild: Ende des Messzeitraums und Analysezeit in Unixzeit, je Zelle des groben Rasters eine Stufe. */
    record Bild(long zeit, long analyse, byte[] stufen) { }

    /** Der Film: gemessen in Schritten von zehn Minuten, danach die Vorhersage des jüngsten Verbunds. */
    static String radar(Path roh) throws IOException {
        List<Bild> neu = new ArrayList<>();
        try (InputStream in = Files.newInputStream(roh.resolve("radar.tar"))) {
            byte[] d;
            while ((d = tarDatei(in)) != null && neu.size() < 64) neu.add(bild(d));
        }
        if (neu.isEmpty()) throw new IOException("leerer Radarverbund");
        long stand = neu.get(0).analyse();
        TreeMap<Long, Bild> film = new TreeMap<>();
        for (Bild b : neu) if ((b.zeit() - stand) % SCHRITT == 0 && b.zeit() >= stand && b.analyse() == stand) film.put(b.zeit(), b);
        if (!film.containsKey(stand)) throw new IOException("Radarverbund ohne Messung");
        for (int k = 1; k <= 6; k++) {
            Path p = roh.resolve("radar-" + 10 * k + ".tar");
            if (!Files.isRegularFile(p)) continue;
            try (InputStream in = Files.newInputStream(p)) {
                byte[] d = tarDatei(in);
                Bild b = d == null ? null : bild(d);
                if (b != null && b.zeit() == stand - (long) k * SCHRITT && b.analyse() == b.zeit()) film.put(b.zeit(), b);
            } catch (IOException | RuntimeException luecke) {
                continue;   // ein fehlendes früheres Bild macht den Film kürzer, nicht falsch
            }
        }
        StringBuilder s = new StringBuilder(RADARZEILE).append("\nraster ").append(RASTER).append('\n');
        for (Bild b : film.values()) {
            s.append("bild ").append(b.zeit()).append(' ').append(b.analyse()).append('\n');
            laeufe(s, b.stufen());
            s.append('\n');
        }
        return s.toString();
    }

    /** Läufe gleicher Stufe: Länge (ohne bei 1) und Buchstabe, a = kein Regen, b bis i = Stufe 1 bis 8, j = kein Radar. */
    private static void laeufe(StringBuilder s, byte[] w) {
        for (int i = 0; i < w.length; ) {
            int e = i + 1;
            while (e < w.length && w[e] == w[i]) e++;
            if (e - i > 1) s.append(e - i);
            s.append((char) ('a' + w[i]));
            i = e;
        }
    }

    /** Die nächste Datei eines tar; {@code null} am Ende. */
    private static byte[] tarDatei(InputStream in) throws IOException {
        byte[] kopf = in.readNBytes(512);
        if (kopf.length < 512 || kopf[0] == 0) return null;
        String g = new String(kopf, 124, 12, StandardCharsets.ISO_8859_1).replace('\0', ' ').strip();
        long n = Long.parseLong(g, 8);
        if (n < 0 || n > ODIM_MAX) throw new IOException("Datei im Radarverbund mit " + n + " Byte");
        byte[] d = in.readNBytes((int) n);
        if (d.length != n) throw new EOFException("Radarverbund abgeschnitten");
        in.skipNBytes((512 - n % 512) % 512);
        return d;
    }

    static Bild bild(byte[] odim) throws IOException {
        Hdf5 h = new Hdf5(odim);
        Map<String, Object> what = h.attribute("what"), where = h.attribute("where"), ds = h.attribute("dataset1/what"),
            w = h.attribute("dataset1/data1/what");
        pruefeGitter(where);
        if (!"ACRR".equals(w.get("quantity"))) throw new IOException("Radar: Größe " + w.get("quantity"));
        long analyse = zeit(what, "date", "time"), beginn = zeit(ds, "startdate", "starttime"), ende = zeit(ds, "enddate", "endtime");
        if (ende <= beginn || ende - beginn > 86_400) throw new IOException("Radar: Zeitraum " + beginn + " bis " + ende);
        double jeStunde = 3600.0 / (ende - beginn), gain = zahl(w, "gain"), offset = zahl(w, "offset"), nodata = zahl(w, "nodata"),
            undetect = zahl(w, "undetect");
        long[] roh = h.feld("dataset1/data1/data", HOEHE, BREITE);
        byte[] fein = new byte[roh.length];
        for (int i = 0; i < roh.length; i++) {
            fein[i] = roh[i] == nodata ? KEIN_RADAR : roh[i] == undetect ? 0 : stufe((gain * roh[i] + offset) * jeStunde);
        }
        return new Bild(ende, analyse, grob(fein, BREITE, HOEHE));
    }

    /** Nur das bekannte Gitter: sonst läge der Regen an der falschen Stelle. */
    private static void pruefeGitter(Map<String, Object> where) throws IOException {
        String p = String.valueOf(where.get("projdef"));
        boolean gut = p.contains("+proj=stere") && p.contains("+lat_ts=60") && p.contains("+lon_0=10") && p.contains("+a=6378137")
            && zahl(where, "xsize") == BREITE && zahl(where, "ysize") == HOEHE && zahl(where, "xscale") == 1000 && zahl(where, "yscale") == 1000
            && Math.abs(zahl(where, "UL_lon") - 1.4633015) < 1e-4 && Math.abs(zahl(where, "UL_lat") - 55.8620871) < 1e-4;
        if (!gut) throw new IOException("Radar: unbekanntes Gitter " + where);
    }

    private static byte stufe(double mmJeStunde) {
        int k = 0;
        while (k < GRENZEN.length && mmJeStunde >= GRENZEN[k]) k++;
        return (byte) k;
    }

    /**
     * Fasst je {@link #RASTER} × {@link #RASTER} Zellen zusammen: die höchste Stufe, die mindestens ein Viertel davon erreicht.
     * So bleibt ein Schauer von 2 km sichtbar, und eine einzelne Störung verschwindet. Misst in der Hälfte der Zellen oder mehr
     * kein Radar, gilt das für alle.
     */
    static byte[] grob(byte[] fein, int breite, int hoehe) {
        int b = breite / RASTER, h = hoehe / RASTER;
        byte[] g = new byte[b * h];
        int[] n = new int[KEIN_RADAR + 1];
        for (int z = 0; z < h; z++) {
            for (int s = 0; s < b; s++) {
                Arrays.fill(n, 0);
                for (int i = 0; i < RASTER; i++) for (int j = 0; j < RASTER; j++) n[fein[(z * RASTER + i) * breite + s * RASTER + j]]++;
                int k = KEIN_RADAR;
                if (2 * n[KEIN_RADAR] < RASTER * RASTER) {
                    int summe = 0;
                    for (k = KEIN_RADAR - 1; k > 0; k--) if ((summe += n[k]) >= VIERTEL) break;
                }
                g[z * b + s] = (byte) k;
            }
        }
        return g;
    }

    private static double zahl(Map<String, Object> m, String k) throws IOException {
        if (m.get(k) instanceof Double d) return d;
        throw new IOException("Radar: " + k + " fehlt");
    }

    private static long zeit(Map<String, Object> m, String tag, String uhr) throws IOException {
        if (!(m.get(tag) instanceof String t) || !(m.get(uhr) instanceof String u)) throw new IOException("Radar: " + tag + " fehlt");
        return LocalDate.parse(t, DateTimeFormatter.ofPattern("uuuuMMdd", Locale.ROOT))
            .atTime(LocalTime.parse(u, DateTimeFormatter.ofPattern("HHmmss", Locale.ROOT))).toEpochSecond(ZoneOffset.UTC);
    }

    /**
     * Der Teil von HDF5, den die Radardateien des DWD benutzen: Superblock 0, Gruppen als Symboltafeln, Attribute mit festen
     * Texten und Zahlen, ein Feld ganzer Zahlen in Stücken mit Deflate und Shuffle. Alles andere wird abgewiesen.
     */
    static final class Hdf5 {
        private final ByteBuffer d;
        private final long wurzel;

        private record Nachricht(int art, int ab, int laenge) { }

        Hdf5(byte[] datei) throws IOException {
            d = ByteBuffer.wrap(datei).order(ByteOrder.LITTLE_ENDIAN);
            if (datei.length < 96 || d.getLong(0) != 0x0a1a0a0d46444889L || d.get(8) != 0 || d.get(13) != 8 || d.get(14) != 8) {
                throw new IOException("HDF5: Superblock");
            }
            wurzel = d.getLong(64);
        }

        private int ort(long adresse) throws IOException {
            if (adresse < 0 || adresse >= d.capacity()) throw new IOException("HDF5: Adresse " + adresse);
            return (int) adresse;
        }

        private List<Nachricht> kopf(long adresse) throws IOException {
            int a = ort(adresse);
            if (d.get(a) != 1) throw new IOException("HDF5: Objektkopf Version " + d.get(a));
            List<Nachricht> l = new ArrayList<>();
            List<int[]> bloecke = new ArrayList<>(List.of(new int[] {a + 16, d.getInt(a + 8)}));
            for (int i = 0; i < bloecke.size() && i < 100; i++) {
                int p = bloecke.get(i)[0], ende = p + bloecke.get(i)[1];
                while (p + 8 <= ende) {
                    int art = d.getShort(p) & 0xffff, n = d.getShort(p + 2) & 0xffff;
                    if (art == 0x10) bloecke.add(new int[] {ort(d.getLong(p + 8)), (int) d.getLong(p + 16)});
                    else if (art != 0) l.add(new Nachricht(art, p + 8, n));
                    p += 8 + n;
                }
            }
            return l;
        }

        private Nachricht nachricht(long adresse, int art) throws IOException {
            for (Nachricht n : kopf(adresse)) if (n.art() == art) return n;
            throw new IOException("HDF5: Nachricht " + art + " fehlt");
        }

        private long finde(String pfad) throws IOException {
            long a = wurzel;
            for (String teil : pfad.split("/")) {
                Nachricht t = nachricht(a, 0x11);
                int heap = ort(d.getLong(t.ab() + 8));
                a = suche(d.getLong(t.ab()), d.getLong(heap + 24), teil, 0);
                if (a < 0) throw new IOException("HDF5: " + pfad + " fehlt");
            }
            return a;
        }

        private long suche(long knoten, long namen, String name, int tiefe) throws IOException {
            int k = ort(knoten);
            if (tiefe > 20) throw new IOException("HDF5: Baum zu tief");
            if (d.getInt(k) == 0x444f4e53) {   // SNOD
                int n = d.getShort(k + 6) & 0xffff;
                for (int i = 0; i < n; i++) if (text(ort(namen + d.getLong(k + 8 + 40 * i)), 255).equals(name)) return d.getLong(k + 16 + 40 * i);
                return -1;
            }
            baum(k, 0);
            int n = d.getShort(k + 6) & 0xffff;
            for (int i = 0; i < n; i++) {
                long a = suche(d.getLong(k + 32 + 16 * i), namen, name, tiefe + 1);
                if (a >= 0) return a;
            }
            return -1;
        }

        private void baum(int k, int art) throws IOException {
            if (d.getInt(k) != 0x45455254 || d.get(k + 4) != art) throw new IOException("HDF5: Baumknoten");   // TREE
        }

        private String text(int a, int hoechstens) {
            int e = a;
            while (e < d.capacity() && e - a < hoechstens && d.get(e) != 0) e++;
            return new String(d.array(), a, e - a, StandardCharsets.UTF_8);
        }

        /** Attribute einer Gruppe: Text als {@code String}, Zahl als {@code Double}, anderes fehlt. */
        Map<String, Object> attribute(String pfad) throws IOException {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Nachricht n : kopf(finde(pfad))) {
                if (n.art() != 0x0c) continue;
                int a = n.ab(), v = d.get(a), nn = d.getShort(a + 2), nt = d.getShort(a + 4), nr = d.getShort(a + 6);
                if (v < 1 || v > 3) throw new IOException("HDF5: Attribut Version " + v);
                int name = a + (v == 3 ? 9 : 8), typ = name + (v == 1 ? auf8(nn) : nn), raum = typ + (v == 1 ? auf8(nt) : nt),
                    wert = raum + (v == 1 ? auf8(nr) : nr);
                int klasse = d.get(typ) & 15, g = d.getInt(typ + 4);
                Object w = klasse == 3 ? text(wert, g).strip() : klasse == 1 && g == 8 ? (Object) d.getDouble(wert)
                    : klasse == 1 && g == 4 ? (Object) (double) d.getFloat(wert) : klasse == 0 ? (Object) (double) ganz(wert, g) : null;
                if (w != null) m.put(text(name, nn), w);
            }
            return m;
        }

        private static int auf8(int n) {
            return n + 7 & ~7;
        }

        private long ganz(int a, int g) throws IOException {
            return switch (g) {
                case 1 -> d.get(a) & 0xffL;
                case 2 -> d.getShort(a) & 0xffffL;
                case 4 -> d.getInt(a) & 0xffffffffL;
                case 8 -> d.getLong(a);
                default -> throw new IOException("HDF5: Zahl mit " + g + " Byte");
            };
        }

        /** Ein Feld vorzeichenloser ganzer Zahlen mit der erwarteten Form. */
        long[] feld(String pfad, int zeilen, int spalten) throws IOException {
            long a = finde(pfad);
            int raum = nachricht(a, 1).ab(), typ = nachricht(a, 3).ab(), lage = nachricht(a, 8).ab();
            int dim = raum + (d.get(raum) == 1 ? 8 : 4), g = d.getInt(typ + 4);
            if (d.get(raum + 1) != 2 || d.getLong(dim) != zeilen || d.getLong(dim + 8) != spalten) throw new IOException("HDF5: Form des Felds");
            if ((d.get(typ) & 15) != 0 || (d.get(typ + 1) & 1) != 0 || g < 1 || g > 4) throw new IOException("HDF5: Typ des Felds");
            if (d.get(lage) != 3 || d.get(lage + 1) != 2 || d.get(lage + 2) != 3) throw new IOException("HDF5: Feld nicht in Stücken");
            int sz = d.getInt(lage + 11), ss = d.getInt(lage + 15);
            if (sz < 1 || ss < 1 || sz > zeilen || ss > spalten) throw new IOException("HDF5: Stück " + sz + " × " + ss);
            long[] w = new long[zeilen * spalten];
            Arrays.fill(w, -1);
            stuecke(d.getLong(lage + 3), filter(a), w, zeilen, spalten, sz, ss, g, 0);
            for (long x : w) if (x < 0) throw new IOException("HDF5: Feld unvollständig");
            return w;
        }

        private List<Integer> filter(long a) throws IOException {
            List<Integer> l = new ArrayList<>();
            for (Nachricht n : kopf(a)) {
                if (n.art() != 0x0b) continue;
                int v = d.get(n.ab()), z = d.get(n.ab() + 1), p = n.ab() + (v == 1 ? 8 : 2);
                for (int i = 0; i < z; i++) {
                    int id = d.getShort(p) & 0xffff;
                    boolean name = v == 1 || id >= 256;
                    int nn = name ? d.getShort(p + 2) : 0, q = p + (name ? 4 : 2), nw = d.getShort(q + 2);
                    p = q + 4 + (v == 1 ? auf8(nn) : nn) + 4 * nw + (v == 1 && nw % 2 == 1 ? 4 : 0);
                    if (id < 1 || id > 3) throw new IOException("HDF5: Filter " + id);
                    l.add(id);
                }
            }
            return l;
        }

        private void stuecke(long knoten, List<Integer> filter, long[] w, int zeilen, int spalten, int sz, int ss, int g, int tiefe) throws IOException {
            int k = ort(knoten);
            baum(k, 1);
            if (tiefe > 20) throw new IOException("HDF5: Baum zu tief");
            int n = d.getShort(k + 6) & 0xffff;
            for (int i = 0; i < n; i++) {
                int e = k + 24 + 40 * i;   // Größe 4, Maske 4, Versatz 3 × 8, Kind 8
                long kind = d.getLong(e + 32);
                if (d.get(k + 5) > 0) {
                    stuecke(kind, filter, w, zeilen, spalten, sz, ss, g, tiefe + 1);
                    continue;
                }
                byte[] s = entpacke(ort(kind), d.getInt(e), d.getInt(e + 4), filter, sz * ss * g, g);
                long z0 = d.getLong(e + 8), s0 = d.getLong(e + 16);
                if (z0 < 0 || s0 < 0 || z0 >= zeilen || s0 >= spalten) throw new IOException("HDF5: Stück bei " + z0 + ", " + s0);
                for (int z = 0; z < sz && z0 + z < zeilen; z++) {
                    for (int x = 0; x < ss && s0 + x < spalten; x++) {
                        long v = 0;
                        for (int b = g - 1; b >= 0; b--) v = v << 8 | s[(z * ss + x) * g + b] & 0xff;
                        w[(int) (z0 + z) * spalten + (int) s0 + x] = v;
                    }
                }
            }
        }

        private byte[] entpacke(int ab, int laenge, int maske, List<Integer> filter, int soll, int g) throws IOException {
            if (laenge < 0 || ab + (long) laenge > d.capacity()) throw new IOException("HDF5: Stück mit " + laenge + " Byte");
            byte[] b = Arrays.copyOfRange(d.array(), ab, ab + laenge);
            for (int i = filter.size() - 1; i >= 0; i--) {
                if ((maske >> i & 1) != 0) continue;
                b = switch (filter.get(i)) {
                    case 1 -> inflate(b, soll + 4);
                    case 2 -> mische(b, g);
                    default -> Arrays.copyOf(b, Math.max(0, b.length - 4));   // Prüfsumme Fletcher-32
                };
            }
            if (b.length != soll) throw new IOException("HDF5: Stück mit " + b.length + " statt " + soll + " Byte");
            return b;
        }

        private static byte[] inflate(byte[] b, int hoechstens) throws IOException {
            Inflater f = new Inflater();
            try {
                f.setInput(b);
                ByteArrayOutputStream o = new ByteArrayOutputStream(hoechstens);
                byte[] p = new byte[65_536];
                while (!f.finished()) {
                    int n = f.inflate(p);
                    if (n == 0 && !f.finished()) throw new IOException("HDF5: Stück abgeschnitten");
                    if (o.size() + n > hoechstens) throw new IOException("HDF5: Stück zu groß");
                    o.write(p, 0, n);
                }
                return o.toByteArray();
            } catch (DataFormatException e) {
                throw new IOException("HDF5: " + e.getMessage(), e);
            } finally {
                f.end();
            }
        }

        private static byte[] mische(byte[] b, int g) {
            byte[] o = new byte[b.length];
            int n = b.length / g;
            for (int i = 0; i < n; i++) for (int k = 0; k < g; k++) o[i * g + k] = b[k * n + i];
            return o;
        }
    }
}
