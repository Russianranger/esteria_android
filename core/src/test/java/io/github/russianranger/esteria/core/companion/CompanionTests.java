package io.github.russianranger.esteria.core.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The companion's wire format, JSON reader, message model, map tiles and loopback link on the host. The
 * JSON below is what Companion.lua's encoder wrote under the Lua 5.1 harness in
 * tests/test_esteria_controller_addons.py; the link is exercised with real loopback sockets standing in for
 * the client's extension. No client or Android API is used.
 */
public final class CompanionTests {
    private static void check(boolean value, String reason) { if (!value) throw new AssertionError(reason); }
    private interface Failing { void run() throws Exception; }
    private static void fails(Failing body, String reason) {
        try { body.run(); } catch (Exception expected) { return; }
        throw new AssertionError("accepted: " + reason);
    }

    static final String READY = "{\"t\":\"ready\"}";
    static final String BAGS = "{\"bags\":[{\"bag\":0,\"icon\":\"Interface\\\\Buttons\\\\Button-Backpack-Up\",\"items\":[{\"count\":1,"
        + "\"icon\":\"Interface\\\\Icons\\\\INV_Misc_Rune_01\",\"id\":6948,\"locked\":false,\"name\":\"Hearthstone\",\"quality\":1,\"slot\":2}],"
        + "\"name\":\"Backpack\",\"slots\":16},{\"bag\":1,\"icon\":\"Interface\\\\Icons\\\\INV_Misc_Bag_09\",\"items\":[{\"count\":5,"
        + "\"icon\":\"Interface\\\\Icons\\\\INV_Misc_Food_01\",\"id\":4540,\"locked\":false,\"name\":\"Tough Hunk of Bread\",\"quality\":1,"
        + "\"slot\":1}],\"name\":\"Small Pouch\",\"slots\":6}],\"t\":\"bags\"}";
    static final String QUESTS = "{\"list\":[{\"collapsed\":true,\"header\":\"Eversong Woods\",\"index\":1},{\"collapsed\":false,"
        + "\"header\":\"Sunstrider Isle\",\"index\":2},{\"complete\":0,\"daily\":false,\"header\":\"Sunstrider Isle\",\"id\":8330,\"index\":3,"
        + "\"item\":\"Interface\\\\Icons\\\\INV_Orb\",\"level\":4,\"objectives\":[{\"done\":false,\"text\":\"Scrying Orb: 0/1\"},{\"done\":true,"
        + "\"text\":\"Journal: 1/1\"}],\"tag\":\"\",\"title\":\"Solanian's Belongings\",\"watched\":false},{\"complete\":1,\"daily\":false,"
        + "\"header\":\"Sunstrider Isle\",\"id\":8335,\"index\":4,\"item\":\"\",\"level\":5,\"objectives\":[],\"tag\":\"\","
        + "\"title\":\"Report to Lanthan Perilon\",\"watched\":false}],\"t\":\"quests\",\"watches\":0}";
    static final String PLAYER = "{\"combat\":false,\"level\":5,\"money\":12345,\"subzone\":\"Sunstrider Isle\",\"t\":\"player\",\"zone\":\"Eversong Woods\"}";
    static final String MAP = "{\"facing\":1.5,\"file\":\"EversongWoods\",\"floor\":0,\"markers\":[{\"complete\":false,\"id\":8330,\"x\":0.3,"
        + "\"y\":0.4}],\"overlays\":[{\"h\":512,\"name\":\"SunstriderIsle\",\"w\":512,\"x\":100,\"y\":20}],\"subzone\":\"Sunstrider Isle\","
        + "\"t\":\"map\",\"tiles\":\"Interface\\\\WorldMap\\\\EversongWoods\\\\EversongWoods\",\"x\":0.25,\"y\":0.5,\"zone\":\"Eversong Woods\"}";
    static final String POSITION = "{\"facing\":1.5,\"file\":\"EversongWoods\",\"t\":\"pos\",\"x\":0.25,\"y\":0.5}";
    static final String QUEST_INFO = "{\"choices\":[],\"description\":\"Find the orb.\\nBring it back.\",\"id\":8330,\"money\":250,"
        + "\"objectives\":\"Find it.\",\"rewards\":[{\"count\":1,\"icon\":\"Interface\\\\Icons\\\\INV_Jewelry_Ring_01\",\"name\":\"Sunstrider Ring\","
        + "\"quality\":2}],\"t\":\"questinfo\",\"xp\":400}";
    static final String ITEM_INFO = "{\"bag\":0,\"count\":1,\"icon\":\"Interface\\\\Icons\\\\INV_Misc_Rune_01\",\"lines\":[{\"color\":\"ffffff\","
        + "\"text\":\"Hearthstone\"},{\"color\":\"00ff00\",\"right\":\"Cooldown\",\"rightColor\":\"ff0000\",\"text\":\"Use: Return home\"}],"
        + "\"slot\":2,\"t\":\"iteminfo\"}";
    static final String USE = "{\"bag\":0,\"key\":\"ALT-CTRL-SHIFT-F12\",\"ok\":true,\"slot\":2,\"t\":\"use\"}";

    public static void main(String[] args) throws Exception {
        wire();
        textures();
        texturePaths();
        json();
        text();
        messages();
        tiles();
        link();
        System.out.println("Companion host checks passed");
    }

    /** Records the link's events in order. */
    private static final class Recorder implements CompanionLink.Events {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        @Override public void connected() { events.add("connected"); }
        @Override public void disconnected() { events.add("disconnected"); }
        @Override public void message(String json) { events.add("message " + json); }
        @Override public void texture(CompanionWire.Texture texture) {
            events.add("texture " + texture.id + " " + texture.width + "x" + texture.height + (texture.available() ? " " + Integer.toHexString(texture.argb()[0]) : ""));
        }
        @Override public void note(String line) { events.add("note " + line); }
        String next() throws InterruptedException {
            String event = events.poll(10, TimeUnit.SECONDS);
            if (event == null) throw new AssertionError("no link event within 10 s");
            return event;
        }
        String nextNot(String prefix) throws InterruptedException {
            String event;
            do event = next(); while (event.startsWith(prefix));
            return event;
        }
    }

    /**
     * A stand-in for the client's extension: connects to IPv4 127.0.0.1 as EsteriaCompanion.cpp does
     * (INADDR_LOOPBACK), says hello, sends and reads frames.
     */
    private static Socket client(int port, String hello) throws IOException {
        Socket socket = new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port);
        socket.setSoTimeout(10000);
        if (hello != null) send(socket, CompanionWire.HELLO, hello.getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    private static void send(Socket socket, byte type, byte[] payload) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(CompanionWire.frame(type, payload));
        out.flush();
    }

    private static void link() throws Exception {
        Recorder recorder = new Recorder();
        CompanionLink link = CompanionLink.open(recorder);
        try {
            Map<String, String> environment = link.environment();
            int port = Integer.parseInt(environment.get(CompanionWire.PORT_VARIABLE));
            String token = environment.get(CompanionWire.TOKEN_VARIABLE);
            check(CompanionWire.validToken(token) && port > 0, "endpoint");
            // Owner Thor report on v51: bound to Android's getLoopbackAddress() (IPv6 ::1), the link was
            // never reached by the client's IPv4 connection. It must listen on IPv4 127.0.0.1.
            check(link.address() instanceof java.net.Inet4Address
                && java.util.Arrays.equals(link.address().getAddress(), new byte[] {127, 0, 0, 1}), "listens on IPv4 127.0.0.1: " + link.address());
            check(!link.connected() && !link.command("hello"), "nothing is queued without a client");

            // A connection without this session's hello is closed and counted.
            try (Socket stranger = client(port, "EC1 " + CompanionWire.newToken(new SecureRandom()))) {
                check(stranger.getInputStream().read() == -1, "a stranger is closed");
            }
            String refusal = recorder.next();
            check(refusal.startsWith("note ") && !refusal.contains(token) && !refusal.contains(Integer.toString(port)), "refusal note: " + refusal);

            Socket first = client(port, "EC1 " + token);
            check(recorder.nextNot("note ").equals("connected"), "connected");
            check(link.connected(), "link reports the client");
            send(first, CompanionWire.MESSAGE, READY.getBytes(StandardCharsets.UTF_8));
            check(recorder.next().equals("message " + READY), "message delivered");
            byte[] pixels = {0, 0, 0, 3, 0, 1, 0, 1, 10, 20, 30, (byte) 255};
            send(first, CompanionWire.TEXTURE, pixels);
            check(recorder.next().equals("texture 3 1x1 ff1e140a"), "texture delivered");
            send(first, CompanionWire.TEXTURE, new byte[] {0, 0, 0, 4, 0, 0, 0, 0});
            check(recorder.next().equals("texture 4 0x0"), "missing texture delivered");

            // Commands and texture requests reach the client in order.
            check(link.command("page map") && link.requestTexture(9, 64, "Interface\\Icons\\INV_Orb"), "queued");
            DataInputStream in = new DataInputStream(first.getInputStream());
            CompanionWire.Frame command = CompanionWire.read(in), request = CompanionWire.read(in);
            check(command.type == 'C' && new String(command.payload, StandardCharsets.US_ASCII).equals("page map"), "command frame");
            check(request.type == 'T' && request.payload[3] == 9 && new String(request.payload, 6, request.payload.length - 6,
                StandardCharsets.US_ASCII).equals("Interface\\Icons\\INV_Orb.blp"), "texture request frame");

            // A newer client replaces the older one without a disconnect in between.
            Socket second = client(port, "EC1 " + token);
            check(recorder.nextNot("note ").equals("connected"), "second connection");
            check(first.getInputStream().read() == -1, "the older connection is closed");
            first.close();
            check(link.command("hello"), "commands go to the newer client");
            CompanionWire.Frame hello = CompanionWire.read(new DataInputStream(second.getInputStream()));
            check(new String(hello.payload, StandardCharsets.US_ASCII).equals("hello"), "newer client gets the command");

            // A frame the app cannot accept ends the connection; the client may connect again.
            OutputStream raw = second.getOutputStream();
            raw.write(new byte[] {(byte) 0x7f, 0, 0, 0, 'M'});
            raw.flush();
            check(recorder.nextNot("note ").equals("disconnected") && !link.connected(), "bad frame disconnects");
            second.close();

            Socket third = client(port, "EC1 " + token);
            check(recorder.nextNot("note ").equals("connected"), "reconnect");
            third.close();
            check(recorder.nextNot("note ").equals("disconnected"), "client closed");

            Map<String, String> facts = link.facts();
            check(facts.get("connections").equals("3") && facts.get("refused").equals("1") && facts.get("messages").equals("1")
                && facts.get("textures").equals("2") && facts.get("connected").equals("false"), "facts " + facts);
            check(!facts.toString().contains(token), "no token in facts");
        } finally {
            link.close();
        }
        boolean listening;
        try {
            new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), Integer.parseInt(link.environment().get(CompanionWire.PORT_VARIABLE))).close();
            listening = true;
        } catch (IOException expected) {
            listening = false;
        }
        check(!listening, "the port still listens after close");
    }

    private static void wire() throws Exception {
        String token = CompanionWire.newToken(new SecureRandom());
        check(CompanionWire.validToken(token), "fresh token is valid");
        check(!CompanionWire.validToken(token.toUpperCase()) && !CompanionWire.validToken(token.substring(1)) && !CompanionWire.validToken(null),
            "only 64 lowercase hex digits");
        check(!token.equals(CompanionWire.newToken(new SecureRandom())), "tokens differ");
        Map<String, String> environment = CompanionWire.environment(43210, token);
        check(environment.equals(Map.of("ESTERIA_COMPANION_PORT", "43210", "ESTERIA_COMPANION_TOKEN", token)), "environment");
        fails(() -> CompanionWire.environment(0, token), "port zero");
        fails(() -> CompanionWire.environment(65536, token), "port past range");
        fails(() -> CompanionWire.environment(1, "x"), "bad token");

        // The client's hello, exactly as EsteriaCompanion.cpp writes it.
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(CompanionWire.frame(CompanionWire.HELLO, ("EC1 " + token).getBytes(StandardCharsets.US_ASCII)));
        stream.write(CompanionWire.frame(CompanionWire.MESSAGE, READY.getBytes(StandardCharsets.UTF_8)));
        ByteArrayInputStream in = new ByteArrayInputStream(stream.toByteArray());
        CompanionWire.Frame hello = CompanionWire.readHello(in);
        check(hello.type == 'H' && CompanionWire.helloMatches(hello, token), "hello matches");
        check(!CompanionWire.helloMatches(hello, CompanionWire.newToken(new SecureRandom())), "another session's token");
        check(!CompanionWire.helloMatches(new CompanionWire.Frame((byte) 'H', ("EC2 " + token).getBytes(StandardCharsets.US_ASCII)), token), "version");
        check(!CompanionWire.helloMatches(new CompanionWire.Frame((byte) 'M', hello.payload), token), "type");
        CompanionWire.Frame message = CompanionWire.read(in);
        check(message.type == 'M' && new String(message.payload, StandardCharsets.UTF_8).equals(READY), "message");
        check(CompanionWire.read(in) == null, "end between frames");

        byte[] command = CompanionWire.command("use 0 2");
        check(command.length == 12 && command[0] == 0 && command[3] == 8 && command[4] == 'C'
            && new String(command, 5, 7, StandardCharsets.US_ASCII).equals("use 0 2"), "command frame");
        fails(() -> CompanionWire.command(""), "empty command");
        fails(() -> CompanionWire.command("use\n0"), "control character");
        fails(() -> CompanionWire.command("x".repeat(257)), "long command");
        fails(() -> CompanionWire.command("p\u00e0ge"), "non-ASCII command");

        byte[] request = CompanionWire.textureRequest(0x01020304, 64, "Interface/Icons/INV_Misc_Rune_01");
        String path = "Interface\\Icons\\INV_Misc_Rune_01.blp";
        check(request[4] == 'T' && request[5] == 1 && request[8] == 4 && request[9] == 0 && request[10] == 64
            && new String(request, 11, request.length - 11, StandardCharsets.US_ASCII).equals(path)
            && request[3] == 7 + path.length(), "texture request frame");
        fails(() -> CompanionWire.textureRequest(1, 64, "C:\\x.blp"), "refused path");
        fails(() -> CompanionWire.textureRequest(1, 70000, "Interface\\x"), "max out of range");

        // Frames the app refuses: a length past 8 MiB, a zero length, a cut frame.
        fails(() -> CompanionWire.read(new ByteArrayInputStream(new byte[] {0, (byte) 0x80, 0, 1, 'M'})), "oversized frame");
        fails(() -> CompanionWire.read(new ByteArrayInputStream(new byte[] {0, 0, 0, 0})), "empty frame");
        fails(() -> CompanionWire.read(new ByteArrayInputStream(new byte[] {0, 0, 0, 5, 'M', 1})), "cut frame");
        fails(() -> CompanionWire.read(new ByteArrayInputStream(new byte[] {0, 0})), "cut header");
        // Before the hello, nothing larger than a hello is read.
        fails(() -> CompanionWire.readHello(new ByteArrayInputStream(CompanionWire.frame(CompanionWire.HELLO, new byte[128]))), "large hello");
        check(CompanionWire.readHello(new ByteArrayInputStream(CompanionWire.frame(CompanionWire.HELLO, new byte[127]))).payload.length == 127,
            "hello bound");
    }

    private static void textures() throws Exception {
        // Two pixels: opaque blue-green-red as B G R A bytes, then half-transparent white.
        byte[] payload = {0, 0, 0, 7, 0, 2, 0, 1, 10, 20, 30, (byte) 255, (byte) 255, (byte) 255, (byte) 255, (byte) 128};
        CompanionWire.Texture texture = CompanionWire.texture(new CompanionWire.Frame((byte) 'X', payload));
        check(texture.id == 7 && texture.width == 2 && texture.height == 1 && texture.available(), "texture header");
        int[] argb = texture.argb();
        check(argb[0] == 0xff1e140a && argb[1] == 0x80ffffff, "BGRA to ARGB");
        CompanionWire.Texture missing = CompanionWire.texture(new CompanionWire.Frame((byte) 'X', new byte[] {0, 0, 0, 9, 0, 0, 0, 0}));
        check(missing.id == 9 && !missing.available(), "unavailable texture");
        fails(() -> CompanionWire.texture(new CompanionWire.Frame((byte) 'X', new byte[] {0, 0, 0, 7, 0, 2, 0, 1, 1, 2, 3})), "short pixels");
        fails(() -> CompanionWire.texture(new CompanionWire.Frame((byte) 'X', new byte[] {0, 0, 0, 7, 0, 2, 0, 0})), "zero height");
        fails(() -> CompanionWire.texture(new CompanionWire.Frame((byte) 'X', new byte[] {0, 0, 0, 7, 8, 1, 0, 1})), "too wide");
        fails(() -> CompanionWire.texture(new CompanionWire.Frame((byte) 'M', new byte[8])), "wrong type");
    }

    private static void texturePaths() {
        check("Interface\\Icons\\INV_Orb.blp".equals(CompanionWire.texturePath("Interface\\Icons\\INV_Orb")), "extension added");
        check("interface\\icons\\x.BLP".equals(CompanionWire.texturePath("interface/icons/x.BLP")), "case and slashes");
        check("Interface\\WorldMap\\Ulduar\\Ulduar2_1.blp".equals(CompanionWire.texturePath("Interface\\WorldMap\\Ulduar\\Ulduar2_1")), "tile");
        check("Interface\\Icons\\v1.5\\x.blp".equals(CompanionWire.texturePath("Interface\\Icons\\v1.5\\x")), "dot in a folder name");
        for (String refused : new String[] {null, "", "Icons\\x", "Interface\\..\\x", "Interface\\\\x", "Interface\\x.tga", "C:\\Interface\\x",
                "Interface\\x?", "Interface\\x*", "Interface\\\"x", "Interface\\x\u0001", "Interface\\\u00e9", "Interface\\" + "x".repeat(227),
                "Interface\\" + "x".repeat(231)})
            check(CompanionWire.texturePath(refused) == null, "refused: " + refused);
        check(CompanionWire.texturePath("Interface\\" + "x".repeat(226)) != null, "longest name with its extension");
    }

    @SuppressWarnings("unchecked")
    private static void json() throws Exception {
        Map<String, Object> m = CompanionJson.object("{\"a\":[1,-2.5,3e2,0.125e-1],\"b\":{\"c\":true,\"d\":false,\"e\":null},"
            + "\"s\":\"q\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\\ud83d\\ude00\"}");
        List<Object> a = (List<Object>) m.get("a");
        check(a.equals(List.of(1.0, -2.5, 300.0, 0.0125)), "numbers " + a);
        Map<String, Object> b = (Map<String, Object>) m.get("b");
        check(Boolean.TRUE.equals(b.get("c")) && Boolean.FALSE.equals(b.get("d")) && b.containsKey("e") && b.get("e") == null, "words");
        check("q\"\\/\b\f\n\r\t\u00e9\ud83d\ude00".equals(m.get("s")), "escapes");
        check(CompanionJson.object(" {\"k\":\"\u00fcn\u00efc\u00f6d\u00e9\"} ").get("k").equals("\u00fcn\u00efc\u00f6d\u00e9"), "raw UTF-8 text and surrounding space");
        check(CompanionJson.parse("[]") instanceof List && CompanionJson.object("{}").isEmpty(), "empty containers");
        check(CompanionJson.integer(Map.of("n", 1e12), "n") == 0 && CompanionJson.whole(Map.of("n", 1e12), "n") == 1000000000000L, "ranges");
        check(CompanionJson.string(Map.of("n", 1.0), "n").isEmpty() && CompanionJson.number(Map.of("n", "1"), "n") == 0, "typed fallbacks");
        String deep = "[".repeat(26) + "]".repeat(26), fine = "[".repeat(25) + "]".repeat(25);
        check(CompanionJson.parse(fine) instanceof List, "25 levels");
        for (String bad : new String[] {"", "{", "{\"a\":1,}", "[1,]", "{\"a\" 1}", "{a:1}", "01", "1.", "-", "1e", "\"\\x\"", "\"\u0001\"",
                "\"\\u12\"", "tru", "nul", "[1] 2", "{\"a\":1}}", "'a'", deep, "NaN", "1e999"})
            fails(() -> CompanionJson.parse(bad), "JSON " + bad);
        fails(() -> CompanionJson.object("[1]"), "not an object");
        fails(() -> CompanionJson.parse("\"" + "x".repeat(CompanionWire.MAX_MESSAGE) + "\""), "longer than a message");
    }

    private static void text() {
        check(CompanionText.plain("|cff1eff00Linen Cloth|r").equals("Linen Cloth"), "color");
        check(CompanionText.plain("|cff0070dd|Hitem:6948:0:0:0:0:0:0:0|h[Hearthstone]|h|r").equals("[Hearthstone]"), "link");
        check(CompanionText.plain("|TInterface\\Icons\\x:0|t 5 Gold|| a|nb").equals(" 5 Gold| a\nb"), "texture, bar, line");
        check(CompanionText.plain("Bar |c then").equals("Bar |c then") && CompanionText.plain("end|").equals("end|"), "lone escapes");
        check(CompanionText.plain(null).isEmpty() && CompanionText.plain("plain").equals("plain"), "plain text");
        check(CompanionText.money(12345).equals("1g 23s 45c") && CompanionText.money(45).equals("45c")
            && CompanionText.money(100).equals("1s 0c") && CompanionText.money(10000).equals("1g 0s 0c") && CompanionText.money(-5).equals("0c"), "money");
    }

    private static void messages() throws Exception {
        check(CompanionState.parse(READY) == CompanionState.Ready.INSTANCE, "ready");
        check(CompanionState.parse("{\"t\":\"later\"}") == null, "unknown kind");

        CompanionState.Quests quests = (CompanionState.Quests) CompanionState.parse(QUESTS);
        check(quests.lines.size() == 4 && quests.watches == 0, "quest lines");
        CompanionState.QuestLine zone = quests.lines.get(0), open = quests.lines.get(1), quest = quests.lines.get(2);
        check(zone.header && zone.collapsed && zone.title.equals("Eversong Woods") && zone.index == 1, "collapsed header");
        check(open.header && !open.collapsed && open.index == 2, "open header");
        check(!quest.header && quest.id == 8330 && quest.index == 3 && quest.level == 4 && quest.complete == 0 && !quest.watched
            && quest.zone.equals("Sunstrider Isle") && quest.item.equals("Interface\\Icons\\INV_Orb")
            && quest.title.equals("Solanian's Belongings"), "quest");
        check(quest.objectives.size() == 2 && !quest.objectives.get(0).done && quest.objectives.get(1).done
            && quest.objectives.get(0).text.equals("Scrying Orb: 0/1"), "objectives");
        check(quests.quest(8335).complete == 1 && quests.quest(1) == null, "lookup");
        check(quest.color.equals("ffd100"), "a quest without a color reads yellow");
        CompanionState.Quests colored = (CompanionState.Quests) CompanionState.parse(
            "{\"t\":\"quests\",\"list\":[{\"id\":1,\"color\":\"ff8040\"},{\"id\":2,\"color\":\"red\"}]}");
        check(colored.lines.get(0).color.equals("ff8040") && colored.lines.get(1).color.equals("ffd100"), "difficulty colors");

        CompanionState.Bags bags = (CompanionState.Bags) CompanionState.parse(BAGS);
        check(bags.bags.size() == 2 && bags.used() == 2 && bags.total() == 22, "bags");
        CompanionState.Item stone = bags.bags.get(0).at(2);
        check(stone.id == 6948 && stone.name.equals("Hearthstone") && stone.quality == 1 && stone.count == 1 && !stone.locked
            && stone.icon.equals("Interface\\Icons\\INV_Misc_Rune_01") && bags.bags.get(0).at(1) == null, "item");
        check(bags.bags.get(1).icon.equals("Interface\\Icons\\INV_Misc_Bag_09") && bags.bags.get(1).at(1).count == 5, "bag");
        CompanionState.Bags odd = (CompanionState.Bags) CompanionState.parse(
            "{\"t\":\"bags\",\"bags\":[{\"bag\":0,\"slots\":4,\"items\":[{\"slot\":5},{\"slot\":0},{\"slot\":4},\"x\"]}]}");
        check(odd.bags.get(0).items.size() == 1 && odd.bags.get(0).at(4) != null, "items outside the bag are dropped");

        CompanionState.Player player = (CompanionState.Player) CompanionState.parse(PLAYER);
        check(player.money == 12345 && player.level == 5 && player.zone.equals("Eversong Woods") && !player.combat, "player");

        CompanionState.GameMap map = (CompanionState.GameMap) CompanionState.parse(MAP);
        check(map.file.equals("EversongWoods") && map.tiles.equals("Interface\\WorldMap\\EversongWoods\\EversongWoods") && map.floor == 0
            && map.x == 0.25 && map.y == 0.5 && map.facing == 1.5, "map");
        check(map.overlays.size() == 1 && map.overlays.get(0).name.equals("SunstriderIsle") && map.overlays.get(0).width == 512
            && map.overlays.get(0).x == 100 && map.overlays.get(0).y == 20, "overlay");
        check(map.markers.size() == 1 && map.markers.get(0).quest == 8330 && map.markers.get(0).x == 0.3 && !map.markers.get(0).complete, "marker");

        CompanionState.Position position = (CompanionState.Position) CompanionState.parse(POSITION);
        check(position.onMap() && position.file.equals("EversongWoods"), "position");
        check(!((CompanionState.Position) CompanionState.parse("{\"t\":\"pos\",\"x\":0,\"y\":0}")).onMap(), "off the map");

        CompanionState.QuestInfo info = (CompanionState.QuestInfo) CompanionState.parse(QUEST_INFO);
        check(info.id == 8330 && info.description.equals("Find the orb.\nBring it back.") && info.money == 250 && info.xp == 400
            && info.rewards.size() == 1 && info.rewards.get(0).quality == 2 && info.choices.isEmpty() && !info.missing, "quest info");

        CompanionState.ItemInfo item = (CompanionState.ItemInfo) CompanionState.parse(ITEM_INFO);
        check(item.lines.size() == 2 && item.lines.get(1).color.equals("00ff00") && item.lines.get(1).right.equals("Cooldown")
            && item.lines.get(1).rightColor.equals("ff0000") && item.lines.get(0).right.isEmpty(), "item info");
        CompanionState.ItemInfo odd2 = (CompanionState.ItemInfo) CompanionState.parse(
            "{\"t\":\"iteminfo\",\"lines\":[{\"text\":\"|cffff0000Red|r\",\"color\":\"zz\"}]}");
        check(odd2.lines.get(0).text.equals("Red") && odd2.lines.get(0).color.equals("ffffff"), "line escapes and a bad color");

        CompanionState.Use use = (CompanionState.Use) CompanionState.parse(USE);
        check(use.ok && use.bag == 0 && use.slot == 2 && use.key.equals("ALT-CTRL-SHIFT-F12"), "use ready");
        CompanionState.Use quest2 = (CompanionState.Use) CompanionState.parse("{\"t\":\"use\",\"quest\":8330,\"ok\":false,\"reason\":\"combat\"}");
        check(!quest2.ok && quest2.quest == 8330 && quest2.bag == -1 && quest2.reason.equals("combat"), "use refused");

        CompanionState.Quests trimmed = (CompanionState.Quests) CompanionState.parse(
            "{\"t\":\"quests\",\"more\":12,\"list\":[{\"id\":5,\"title\":\"q\",\"brief\":true}]}");
        check(trimmed.more == 12 && trimmed.lines.get(0).brief && trimmed.lines.get(0).objectives.isEmpty() && !quest.brief && quests.more == 0,
            "a long log's brief quests and the count left out");
        CompanionState.AddOnError error = (CompanionState.AddOnError) CompanionState.parse(
            "{\"t\":\"error\",\"where\":\"player\",\"message\":\"Companion.lua:200: boom\\nstack\"}");
        check(error.where.equals("player") && error.message.equals("Companion.lua:200: boom stack"), "add-on error, one line");
        StringBuilder many = new StringBuilder("{\"t\":\"quests\",\"list\":[");
        for (int i = 0; i < 2100; i++) many.append(i == 0 ? "" : ",").append("{\"id\":").append(i + 1).append(",\"title\":\"q\"}");
        CompanionState.Quests bounded = (CompanionState.Quests) CompanionState.parse(many.append("]}").toString());
        check(bounded.lines.size() == CompanionState.MAX_LIST, "lists are bounded");
        fails(() -> CompanionState.parse("[1]"), "not an object");
    }

    private static void tiles() {
        List<MapTiles.Tile> detail = MapTiles.detail("Interface\\WorldMap\\EversongWoods\\EversongWoods");
        check(detail.size() == 12, "twelve detail tiles");
        check(detail.get(0).path.equals("Interface\\WorldMap\\EversongWoods\\EversongWoods1") && detail.get(0).x == 0 && detail.get(0).y == 0, "first");
        check(detail.get(5).path.endsWith("EversongWoods6") && detail.get(5).x == 256 && detail.get(5).y == 256, "sixth");
        check(detail.get(11).x == 768 && detail.get(11).y == 512 && detail.get(11).u == 1, "last");
        check(MapTiles.detail("").isEmpty(), "no map");

        // A 300 x 200 overlay at (100, 20): two across, one down; the second is 44 pixels of a 64-pixel file.
        List<MapTiles.Tile> overlay = MapTiles.overlay("Interface\\WorldMap\\Elwynn\\Goldshire", 300, 200, 100, 20);
        check(overlay.size() == 2, "overlay tiles");
        MapTiles.Tile first = overlay.get(0), second = overlay.get(1);
        check(first.path.endsWith("Goldshire1") && first.x == 100 && first.y == 20 && first.width == 256 && first.height == 200
            && first.u == 1f && first.v == 200f / 256f, "first overlay tile");
        check(second.path.endsWith("Goldshire2") && second.x == 356 && second.width == 44 && second.u == 44f / 64f, "partial column");
        List<MapTiles.Tile> square = MapTiles.overlay("O", 512, 512, 0, 0);
        check(square.size() == 4 && square.get(2).path.equals("O3") && square.get(2).y == 256 && square.get(3).v == 1f, "full tiles");
        List<MapTiles.Tile> small = MapTiles.overlay("S", 10, 10, 5, 5);
        check(small.size() == 1 && small.get(0).u == 10f / 16f, "smallest file is 16");
        check(MapTiles.overlay("", 10, 10, 0, 0).isEmpty() && MapTiles.overlay("O", 0, 10, 0, 0).isEmpty()
            && MapTiles.overlay("O", 4096, 10, 0, 0).isEmpty(), "refused overlays");
    }
}
