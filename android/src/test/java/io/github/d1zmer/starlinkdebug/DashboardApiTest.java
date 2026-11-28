package io.github.d1zmer.starlinkdebug;

import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type.TYPE_UINT64;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;

import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServiceDescriptor;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.ProtoFileDescriptorSupplier;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.protobuf.services.ProtoReflectionService;
import io.grpc.stub.ServerCalls;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public final class DashboardApiTest {
    private static final String PACKAGE = "SpaceX.API.Device";
    private static final String SERVICE = PACKAGE + ".Device";

    @Test
    public void reflectsLegacyFirmwareAndUsesTheDashboardContract() throws Exception {
        var file = mockSchema();
        var input = file.findMessageTypeByName("Request");
        var output = file.findMessageTypeByName("Response");
        var rpc = MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Handle"))
                .setRequestMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(input)))
                .setResponseMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(output)))
                .build();
        var descriptor = ServiceDescriptor.newBuilder(SERVICE).addMethod(rpc)
                .setSchemaDescriptor((ProtoFileDescriptorSupplier) () -> file).build();

        var calls = new ArrayList<String>();
        var service = ServerServiceDefinition.builder(descriptor).addMethod(rpc,
                ServerCalls.asyncUnaryCall((request, reply) -> {
                    String field = request.getAllFields().keySet().iterator().next().getName();
                    calls.add(field);
                    var response = DynamicMessage.newBuilder(output);
                    if (field.equals("get_history")) {
                        var history = output.findFieldByName("dish_get_history");
                        var samples = DynamicMessage.newBuilder(history.getMessageType());
                        samples.setField(history.getMessageType().findFieldByName("current"), 6L);
                        for (long value : new long[]{50L, 60L, 30L, 40L}) {
                            samples.addRepeatedField(history.getMessageType().findFieldByName("pop_ping_latency_ms"), value);
                        }
                        response.setField(history, samples.build());
                    }
                    reply.onNext(response.build());
                    reply.onCompleted();
                })).build();
        String name = InProcessServerBuilder.generateName();
        var server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(service).addService(ProtoReflectionService.newInstance()).build().start();
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        try {
            var starlink = new StarlinkClient(channel);
            var api = new DashboardApi(starlink, starlink, "15");
            assertFalse(api.handle(json("{\"cmd\":\"reboot\",\"method\":\"GET\"}")).get("ok").getAsBoolean());
            assertFalse(api.handle(json("{\"cmd\":\"raw\",\"method\":\"POST\",\"body\":{\"request\":[]}}")).get("ok").getAsBoolean());
            assertTrue(calls.isEmpty());

            var fields = api.handle(json("{\"cmd\":\"fields\",\"params\":{\"target\":\"router\"}}"));
            assertEquals(json("{\"fields\":[\"get_history\",\"get_status\",\"reboot\"]}").get("fields"),
                    fields.getAsJsonObject("data").get("fields"));

            var router = api.handle(json("{\"cmd\":\"router_status\"}"));
            assertTrue(router.toString(), router.get("ok").getAsBoolean());
            assertEquals("get_status", router.get("used").getAsString());
            assertEquals("192.168.1.1:9000", router.get("target").getAsString());

            var response = api.handle(json("{\"cmd\":\"history\",\"params\":{\"samples\":\"3\"}}"));
            assertTrue(response.toString(), response.get("ok").getAsBoolean());
            var history = response.getAsJsonObject("data").getAsJsonObject("dishGetHistory");
            assertEquals(json("{\"values\":[\"40\",\"50\",\"60\"]}").get("values"), history.get("popPingLatencyMs"));
            assertEquals(3, history.getAsJsonObject("_meta").get("returned").getAsInt());

            var raw = api.handle(json("{\"cmd\":\"raw\",\"method\":\"POST\",\"body\":{\"target\":\"dish\",\"request\":{\"getStatus\":{}}}}"));
            assertTrue(raw.toString(), raw.get("ok").getAsBoolean());
            assertTrue(api.handle(json("{\"cmd\":\"reboot\",\"method\":\"POST\"}")).get("ok").getAsBoolean());
            assertEquals(List.of("get_status", "get_history", "get_status", "reboot"), calls);
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static FileDescriptor mockSchema() throws Exception {
        var messages = FileDescriptor.buildFrom(FileDescriptorProto.newBuilder()
                .setName("messages.proto").setPackage(PACKAGE).setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder().setName("Empty"))
                .addMessageType(DescriptorProto.newBuilder().setName("History")
                        .addField(FieldDescriptorProto.newBuilder().setName("current").setNumber(1).setType(TYPE_UINT64))
                        .addField(FieldDescriptorProto.newBuilder().setName("pop_ping_latency_ms").setNumber(2)
                                .setType(TYPE_UINT64).setLabel(LABEL_REPEATED)))
                .build(), new FileDescriptor[0]);
        return FileDescriptor.buildFrom(FileDescriptorProto.newBuilder()
                .setName("device.proto").setPackage(PACKAGE).setSyntax("proto3")
                .addDependency(messages.getName())
                .addMessageType(DescriptorProto.newBuilder().setName("Request")
                        .addField(messageField("get_status", 1, "Empty"))
                        .addField(messageField("get_history", 2, "Empty"))
                        .addField(messageField("reboot", 3, "Empty"))
                        .addField(FieldDescriptorProto.newBuilder().setName("id").setNumber(4).setType(TYPE_UINT64)))
                .addMessageType(DescriptorProto.newBuilder().setName("Response")
                        .addField(messageField("dish_get_history", 1, "History")))
                .addService(ServiceDescriptorProto.newBuilder().setName("Device")
                        .addMethod(MethodDescriptorProto.newBuilder().setName("Handle")
                                .setInputType("." + PACKAGE + ".Request").setOutputType("." + PACKAGE + ".Response")))
                .build(), new FileDescriptor[]{messages});
    }

    private static FieldDescriptorProto.Builder messageField(String name, int number, String type) {
        return FieldDescriptorProto.newBuilder().setName(name).setNumber(number)
                .setType(TYPE_MESSAGE).setTypeName("." + PACKAGE + "." + type);
    }
}
