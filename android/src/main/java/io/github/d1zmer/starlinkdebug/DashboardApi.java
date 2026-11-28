package io.github.d1zmer.starlinkdebug;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.protobuf.Descriptors.FieldDescriptor;

import io.grpc.StatusRuntimeException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

final class DashboardApi {
    static final String DISH = "192.168.100.1";
    static final int DISH_PORT = 9200;
    static final String ROUTER = "192.168.1.1";
    static final int ROUTER_PORT = 9000;

    private final StarlinkClient dish;
    private final StarlinkClient router;
    private final String androidVersion;

    private record Command(boolean router, boolean post, String... requests) {}

    DashboardApi(StarlinkClient dish, StarlinkClient router, String androidVersion) {
        this.dish = dish;
        this.router = router;
        this.androidVersion = androidVersion;
    }

    JsonObject handle(JsonObject input) {
        var cmd = string(input, "cmd");
        var params = object(input, "params");
        if (cmd.equals("probe")) return probe();

        var command = command(cmd);
        boolean post = string(input, "method").equals("POST");
        boolean useRouter = command != null && command.router();
        JsonObject request = null;
        if (cmd.equals("raw")) {
            if (!post) return error("Raw requests require POST.");
            var body = object(input, "body");
            var target = string(body, "target");
            if (!target.isEmpty() && !target.equals("dish") && !target.equals("router")) {
                return error("Unknown Starlink device.");
            }
            useRouter = target.equals("router");
            if (!body.has("request") || !body.get("request").isJsonObject()) {
                return error("The Raw API request must be a JSON object.");
            }
            request = body.getAsJsonObject("request");
        } else if (cmd.equals("fields")) {
            useRouter = string(params, "target").equals("router");
        } else if (command == null) {
            return error("Unknown command: " + cmd);
        } else if (command.post() && !post) {
            return error("Changing the device requires POST.");
        }

        var target = useRouter ? ROUTER + ":" + ROUTER_PORT : DISH + ":" + DISH_PORT;
        var client = useRouter ? router : dish;
        long started = System.nanoTime();
        String used = null;
        JsonObject result;
        try {
            var schema = client.schema(!string(params, "fresh").isEmpty());
            if (cmd.equals("fields")) {
                var fields = new JsonArray();
                schema.request().getFields().stream()
                        .filter(field -> field.getJavaType() == FieldDescriptor.JavaType.MESSAGE)
                        .map(FieldDescriptor::getName).sorted().forEach(fields::add);
                var data = new JsonObject();
                data.addProperty("target", target);
                data.add("fields", fields);
                return success(data);
            }

            if (request == null) {
                used = supportedRequest(schema, command.requests());
                if (used == null) {
                    schema = client.schema(true);
                    used = supportedRequest(schema, command.requests());
                }
                if (used == null) {
                    return error("This firmware does not support " + String.join(" / ", command.requests()) + ".");
                }
                var payload = new JsonObject();
                if (cmd.equals("unstow")) payload.addProperty("unstow", true);
                if (cmd.equals("gps_on") || cmd.equals("gps_off")) {
                    payload.addProperty("inhibit_gps", cmd.equals("gps_off"));
                }
                request = new JsonObject();
                request.add(used, payload);
            }

            var data = client.invoke(schema, request);
            if (cmd.equals("history")) orderHistory(data, samples(params));
            result = success(data);
        } catch (StatusRuntimeException e) {
            result = error(e.getStatus().toString());
            switch (e.getStatus().getCode()) {
                case UNAVAILABLE, DEADLINE_EXCEEDED -> result.addProperty("hint", useRouter
                        ? "Check that your phone is on the Starlink Wi-Fi. The Starlink router is unavailable in Bypass Mode."
                        : "Connect your phone to the Starlink network and check that its route to the dish is available.");
                case PERMISSION_DENIED -> result.addProperty("hint", cmd.equals("location")
                        ? "Check local location access in the Starlink app. Some plans do not expose it."
                        : "The Starlink device rejected this request on the current firmware.");
                case UNIMPLEMENTED -> result.addProperty("hint", "The device does not expose this gRPC method.");
                default -> {}
            }
        } catch (IOException e) {
            result = error(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = error("Request interrupted.");
        }
        if (used != null && command.requests().length > 1) result.addProperty("used", used);
        result.addProperty("target", target);
        result.addProperty("ms", elapsed(started));
        if (request != null) result.add("request", request);
        return result;
    }

    private static Command command(String cmd) {
        return switch (cmd) {
            case "status" -> new Command(false, false, "get_status");
            case "history" -> new Command(false, false, "get_history");
            case "device_info" -> new Command(false, false, "get_device_info");
            case "diagnostics" -> new Command(false, false, "get_diagnostics");
            case "obstruction_map" -> new Command(false, false, "dish_get_obstruction_map", "get_obstruction_map");
            case "location" -> new Command(false, false, "get_location");
            case "dish_context" -> new Command(false, false, "dish_get_context");
            case "dish_config" -> new Command(false, false, "dish_get_config");
            case "reboot" -> new Command(false, true, "reboot");
            case "stow", "unstow" -> new Command(false, true, "dish_stow");
            case "gps_on", "gps_off" -> new Command(false, true, "dish_inhibit_gps");
            case "router_status" -> new Command(true, false, "wifi_get_status", "get_status");
            case "router_clients" -> new Command(true, false, "wifi_get_clients", "get_clients");
            case "router_diagnostics" -> new Command(true, false, "wifi_get_diagnostics", "get_diagnostics");
            case "router_info" -> new Command(true, false, "get_device_info");
            case "router_reboot" -> new Command(true, true, "reboot");
            default -> null;
        };
    }

    private static String supportedRequest(StarlinkClient.Schema schema, String[] candidates) {
        for (String name : candidates) {
            if (schema.request().findFieldByName(name) != null) return name;
        }
        return null;
    }

    private static int samples(JsonObject params) {
        try {
            return Integer.parseInt(string(params, "samples"));
        } catch (NumberFormatException e) {
            return 900;
        }
    }

    private static void orderHistory(JsonObject data, int samples) {
        if (!data.has("dishGetHistory")) return;
        var history = data.getAsJsonObject("dishGetHistory");
        long current = history.has("current") ? Math.max(0, history.get("current").getAsLong()) : 0;
        int bufferSize = 0;
        for (var entry : history.entrySet()) {
            if (sampleArray(entry.getValue())) bufferSize = Math.max(bufferSize, entry.getValue().getAsJsonArray().size());
        }

        int valid = (int) Math.min(current, bufferSize);
        int keep = samples > 0 ? Math.min(samples, valid) : valid;
        for (var entry : history.entrySet()) {
            if (!sampleArray(entry.getValue())) continue;
            var values = entry.getValue().getAsJsonArray();
            int length = values.size();
            int used = (int) Math.min(current, length);
            int start = current >= length ? (int) (current % length) : 0;
            var ordered = new JsonArray();
            for (int i = Math.max(0, used - keep); i < used; i++) {
                ordered.add(values.get((start + i) % length));
            }
            entry.setValue(ordered);
        }
        var meta = new JsonObject();
        meta.addProperty("current", current);
        meta.addProperty("bufferSize", bufferSize);
        meta.addProperty("validSamples", valid);
        meta.addProperty("returned", keep);
        meta.addProperty("sampleIntervalS", 1);
        history.add("_meta", meta);
    }

    private static boolean sampleArray(JsonElement value) {
        return value.isJsonArray() && !value.getAsJsonArray().isEmpty()
                && value.getAsJsonArray().get(0).isJsonPrimitive();
    }

    private JsonObject probe() {
        var data = new JsonObject();
        data.addProperty("android", androidVersion);
        data.addProperty("server_time", Instant.now().toString());
        data.add("dish", probeAddress(DISH, DISH_PORT));
        data.add("router", probeAddress(ROUTER, ROUTER_PORT));
        var internet = probeAddress("1.1.1.1", 443);
        try {
            InetAddress.getByName("www.starlink.com");
            internet.addProperty("dns", true);
        } catch (IOException e) {
            internet.addProperty("dns", false);
        }
        data.add("internet", internet);
        return success(data);
    }

    private static JsonObject probeAddress(String host, int port) {
        var data = new JsonObject();
        data.addProperty("host", host + ":" + port);
        long started = System.nanoTime();
        var tcp = new JsonObject();
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 2_000);
            tcp.addProperty("ok", true);
        } catch (IOException e) {
            tcp = error(e.getMessage());
        }
        tcp.addProperty("ms", elapsed(started));
        data.add("tcp", tcp);
        return data;
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    static JsonObject object(JsonObject input, String key) {
        var value = input.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    static String string(JsonObject input, String key) {
        var value = input.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }

    static JsonObject success(JsonObject data) {
        var result = new JsonObject();
        result.addProperty("ok", true);
        result.add("data", data);
        return result;
    }

    static JsonObject error(String detail) {
        var result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("error", detail);
        return result;
    }
}
