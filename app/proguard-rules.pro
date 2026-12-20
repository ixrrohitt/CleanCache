# Shizuku instantiates UserService by class name
-keep class com.night.cachecleaner.UserService { *; }
-keep class com.night.cachecleaner.IUserService { *; }
-keep class com.night.cachecleaner.IUserService$* { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.**
-dontwarn moe.shizuku.**
-dontwarn android.**
