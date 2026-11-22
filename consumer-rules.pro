# Consumer R8/ProGuard rules for mozia-android, applied to every app that depends on it.
#
# The SDK decodes JSON with Gson, by reflection, into its own model classes. Gson 2.10.1
# ships no R8 rules of its own, so without these a minified app (R8 full mode is the AGP 8
# default) renames or strips model fields and drops the generic signatures Gson reads.

# Generic signatures: `object : TypeToken<PaginatedResponse<MoziaRecord>>() {}` is how the
# SDK tells Gson the element type. Without the Signature attribute the anonymous subclass
# has no type argument and Gson throws "TypeToken must be created with a type argument".
# InnerClasses/EnclosingMethod keep nested model classes resolvable; annotations carry
# @SerializedName.
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*

-keep class com.google.gson.reflect.TypeToken { *; }
-keep,allowobfuscation class * extends com.google.gson.reflect.TypeToken

# Every field Gson reads or writes by name: @SerializedName fields anywhere, and all fields
# and constructors of the SDK's own classes (models, request bodies, Pusher frames). The
# public API is kept by name anyway; this also keeps the fields R8 would otherwise treat as
# never written, because only Gson writes them.
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class io.mozia.sdk.** {
    <fields>;
    <init>(...);
}
-keepclassmembers enum io.mozia.sdk.** { *; }
