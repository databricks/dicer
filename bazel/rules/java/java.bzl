"""Java rules for the Dicer open source build."""

load("@protobuf//bazel:java_proto_library.bzl", _java_proto_library = "java_proto_library")
load("@rules_java//java:java_library.bzl", "java_library")

# The protobuf and gRPC runtime that the internal `java_proto_library` exports.
_JAVA_PROTO_RUNTIME_EXPORTS = [
    "@com_google_protobuf_protobuf_java",
    "@scala_proto_rules_grpc_api",
    "@scala_proto_rules_grpc_stub",
]

# Attributes that every Bazel rule accepts. They apply to the internal `_java_proto_library` as well
# as the public `java_library`, so that, for example, `tags = ["manual"]` applies to both.
_COMMON_ATTRIBUTES = [
    "features",
    "tags",
    "testonly",
]

def java_proto_library(name, visibility = None, **kwargs):
    """Generates Java code for `proto_library` targets and exports the protobuf and gRPC runtime.

    The upstream `java_proto_library` does not export its runtime. This matches the internal
    behavior, so that the same deps can work in open source too.

    Args:
      name: The name of the Java proto library.
      visibility: The visibility of the Java proto library.
      **kwargs: The attributes of the upstream `java_proto_library`, such as `deps` and `tags`.
    """
    common_attributes = {key: kwargs[key] for key in _COMMON_ATTRIBUTES if key in kwargs}
    generated_name = name + "_generated"
    _java_proto_library(
        name = generated_name,
        visibility = ["//visibility:private"],
        **kwargs
    )
    java_library(
        name = name,
        exports = [":" + generated_name] + _JAVA_PROTO_RUNTIME_EXPORTS,
        visibility = visibility,
        **common_attributes
    )
