-keep class io.netty.**{*;}

# Ktor Server - 保留所有类和成员，防止反射获取构造函数时 single() 崩溃
-keep class io.ktor.server.engine.** { *; }
-keep class io.ktor.server.netty.** { *; }
-keep class io.ktor.server.application.** { *; }
-keep class io.ktor.server.routing.** { *; }
-keep class io.ktor.server.plugins.** { *; }
-keep class io.ktor.server.config.** { *; }
-keep class io.ktor.server.http.** { *; }
-keep class io.ktor.events.** { *; }

# 保留 Ktor 内部反射使用的类和构造函数
-keepclassmembers class io.ktor.server.engine.** {
    <init>(...);
}
-keepclassmembers class io.ktor.server.netty.** {
    <init>(...);
}

# 保留 kotlinx.serialization 相关类（TtsParams 等使用 @Serializable）
-keep class kotlinx.serialization.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.* <fields>;
}

# 保留本模块中 @Serializable 的转发器数据类（TtsParams/Voice/Engine/OpenAiSpeechRequest 等），
# 否则 release 混淆后 Ktor 用 kotlinx.serialization 反序列化请求体时会因类/序列化器丢失
# 抛出 "Array has more than one element"（反射查找构造函数 single() 失败）。
-keep class com.github.jing332.server.forwarder.** { *; }
-keepclassmembers class com.github.jing332.server.forwarder.** {
    kotlinx.serialization.KSerializer serializer(...);
    *** Companion;
}
-keep class com.github.jing332.server.forwarder.**$$serializer { *; }

# 保护 lib-server 顶层 server 包（CustomNetty/Server/installPlugins 等），
# 否则 R8 混淆会裁剪 embeddedServer 反射查找的引擎工厂(CustomNetty)，
# 导致转发器启动时抛 "Array has more than one element"（反射查找构造函数 single() 失败）。
-keep class com.github.jing332.server.** { *; }
-keepclassmembers class com.github.jing332.server.** {
    <init>(...);
    kotlinx.serialization.KSerializer serializer(...);
    *** Companion;
}
