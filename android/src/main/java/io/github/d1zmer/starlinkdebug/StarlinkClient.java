package io.github.d1zmer.starlinkdebug;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

final class StarlinkClient {
    private static final String SERVICE = "SpaceX.API.Device.Device";
    private static final long SCHEMA_TTL = TimeUnit.MINUTES.toNanos(10);
    private static final JsonFormat.Parser PARSER = JsonFormat.parser();
    private static final JsonFormat.Printer PRINTER = JsonFormat.printer().omittingInsignificantWhitespace();

    private final Channel channel;
    record Schema(Descriptor request, MethodDescriptor<DynamicMessage, DynamicMessage> handle,
                  JsonFormat.TypeRegistry types) {}

    private Schema schema;
    private long schemaLoadedAt;

    StarlinkClient(Channel channel) {
        this.channel = channel;
    }

    synchronized Schema schema(boolean fresh)
            throws IOException, InterruptedException {
        if (!fresh && schema != null && System.nanoTime() - schemaLoadedAt < SCHEMA_TTL) {
            return schema;
        }

        Map<String, FileDescriptorProto> files = new HashMap<>();
        for (ByteString bytes : reflect()) {
            FileDescriptorProto file = FileDescriptorProto.parseFrom(bytes);
            files.put(file.getName(), file);
        }

        Map<String, FileDescriptor> built = new HashMap<>();
        for (FileDescriptorProto file : files.values()) {
            if (file.getServiceList().stream().noneMatch(service ->
                    (file.getPackage() + "." + service.getName()).equals(SERVICE))) continue;
            try {
                var service = buildFile(file.getName(), files, built).findServiceByName("Device");
                var method = service.findMethodByName("Handle");
                if (method == null || method.isClientStreaming() || method.isServerStreaming()) {
                    throw new IOException("The Starlink device does not expose a unary Handle RPC.");
                }
                var handle = MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                        .setType(MethodDescriptor.MethodType.UNARY)
                        .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Handle"))
                        .setRequestMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(method.getInputType())))
                        .setResponseMarshaller(ProtoUtils.marshaller(DynamicMessage.getDefaultInstance(method.getOutputType())))
                        .build();
                var types = JsonFormat.TypeRegistry.newBuilder().add(method.getInputType()).add(method.getOutputType());
                schema = new Schema(method.getInputType(), handle, types.build());
                schemaLoadedAt = System.nanoTime();
                return schema;
            } catch (DescriptorValidationException e) {
                throw new IOException("Invalid Starlink gRPC reflection schema.", e);
            }
        }
        throw new IOException("The Starlink gRPC service was missing from the reflection response.");
    }

    JsonObject invoke(Schema schema, JsonObject request) throws IOException {
        var message = DynamicMessage.newBuilder(schema.request());
        PARSER.usingTypeRegistry(schema.types()).merge(request.toString(), message);
        var response = ClientCalls.blockingUnaryCall(channel, schema.handle(), deadline(), message.build());
        return JsonParser.parseString(PRINTER.usingTypeRegistry(schema.types()).print(response)).getAsJsonObject();
    }

    private List<ByteString> reflect() throws InterruptedException {
        try {
            var request = ServerReflectionRequest.newBuilder().setFileContainingSymbol(SERVICE).build();
            ServerReflectionResponse response = reflectionCall(ServerReflectionGrpc.getServerReflectionInfoMethod(), request);
            if (response.hasErrorResponse()) {
                throw Status.fromCodeValue(response.getErrorResponse().getErrorCode())
                        .withDescription(response.getErrorResponse().getErrorMessage()).asRuntimeException();
            }
            return response.getFileDescriptorResponse().getFileDescriptorProtoList();
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != Status.Code.UNIMPLEMENTED) throw e;
        }

        var request = io.grpc.reflection.v1alpha.ServerReflectionRequest.newBuilder()
                .setFileContainingSymbol(SERVICE).build();
        var method = io.grpc.reflection.v1alpha.ServerReflectionGrpc.getServerReflectionInfoMethod();
        var response = reflectionCall(method, request);
        if (response.hasErrorResponse()) {
            throw Status.fromCodeValue(response.getErrorResponse().getErrorCode())
                    .withDescription(response.getErrorResponse().getErrorMessage()).asRuntimeException();
        }
        return response.getFileDescriptorResponse().getFileDescriptorProtoList();
    }

    private <Req, Res> Res reflectionCall(MethodDescriptor<Req, Res> method, Req request)
            throws InterruptedException {
        ClientCall<Req, Res> call = channel.newCall(method, deadline());
        CompletableFuture<Res> result = new CompletableFuture<>();
        StreamObserver<Req> stream = ClientCalls.asyncBidiStreamingCall(call, new StreamObserver<>() {
            @Override public void onNext(Res value) { result.complete(value); }
            @Override public void onError(Throwable error) { result.completeExceptionally(error); }
            @Override public void onCompleted() {
                result.completeExceptionally(Status.INTERNAL.withDescription("Empty gRPC reflection response").asRuntimeException());
            }
        });
        try {
            stream.onNext(request);
            stream.onCompleted();
            return result.get();
        } catch (ExecutionException e) {
            throw Status.fromThrowable(e.getCause()).asRuntimeException();
        } finally {
            call.cancel("Finished reading the reflection response", null);
        }
    }

    private static CallOptions deadline() {
        return CallOptions.DEFAULT.withDeadlineAfter(12, TimeUnit.SECONDS);
    }

    private static FileDescriptor buildFile(String name, Map<String, FileDescriptorProto> files,
            Map<String, FileDescriptor> built) throws IOException, DescriptorValidationException {
        if (built.containsKey(name)) {
            FileDescriptor descriptor = built.get(name);
            if (descriptor == null) throw new IOException("Cyclic gRPC schema dependency: " + name);
            return descriptor;
        }
        var file = files.get(name);
        if (file == null) throw new IOException("Missing gRPC schema dependency: " + name);
        built.put(name, null);
        var dependencies = new FileDescriptor[file.getDependencyCount()];
        for (int i = 0; i < dependencies.length; i++) {
            dependencies[i] = buildFile(file.getDependency(i), files, built);
        }
        var descriptor = FileDescriptor.buildFrom(file, dependencies);
        built.put(name, descriptor);
        return descriptor;
    }
}
