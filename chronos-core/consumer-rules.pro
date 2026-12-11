# Keep Android services invoked reflectively by the OS
-keep class io.github.sahilmakkar.chronos.ChronosJobService { <init>(); }
-keep class io.github.sahilmakkar.chronos.ChronosForegroundService { <init>(); }
