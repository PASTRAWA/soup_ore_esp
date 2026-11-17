package mcoresp;

/** Ore block id'leri (1.8.9 legacy id) + renkler. */
public final class OreDefs {

    public static final class OreDef {
        public final int id;
        public final String name;
        public final int rgb;

        public OreDef(int id, String name, int rgb) {
            this.id = id;
            this.name = name;
            this.rgb = rgb;
        }
    }

    public static final OreDef[] ALL = {
            new OreDef(56,  "Elmas",           0x00FFFF),
            new OreDef(14,  "Altın",           0xFFD700),
            new OreDef(129, "Zümrüt",          0x00CC44),
            new OreDef(11,  "Lav Gölü (Y≤16)", 0xFF6600),
            new OreDef(52,  "Spawner",         0xAA44FF),
            new OreDef(54,  "Sandık (Y≤55)",   0xD28E3B),
            new OreDef(15,  "Demir",           0xD8AF93),
            new OreDef(16,  "Kömür",           0x404040),
            new OreDef(73,  "Kızıltaş",        0xFF2222),
            new OreDef(21,  "Lapis",           0x1A4CBB),
            new OreDef(153, "Kuvars",          0xE6D9D1),
    };

    private static final java.util.HashMap<Integer, OreDef> MAP = new java.util.HashMap<>();
    static {
        for (OreDef o : ALL) MAP.put(o.id, o);
        // Parlayan kızıltaş (74) -> Kızıltaş (73) ile aynı tanımı paylaşsın
        MAP.put(74, MAP.get(73));
        MAP.put(10, MAP.get(11));
        MAP.put(146, MAP.get(54));
    }

    public static OreDef byId(int id) {
        return MAP.get(id);
    }

    private OreDefs() { }
}
