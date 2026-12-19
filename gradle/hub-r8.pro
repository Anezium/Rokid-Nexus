# The CXR SDK calls into vendor code through JNI and runtime callbacks.
-keep class com.rokid.** { *; }

# The two hubs and independently installed plugins communicate over Binder.
-keep class com.anezium.rokidbus.client.IBus** { *; }

# KADB constructs a provider whose mappings and service implementations load by name.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
