# Consumer ProGuard/R8 rules for @simba-dev/react-native-media-player
# Prevents R8 from stripping or renaming libmpv JNI callbacks, Fabric
# <SimbaVideo> ViewManager / Surface classes, MediaPlaybackService, or PiP.
-keep class com.simba.player.** { *; }
-keep class com.facebook.react.viewmanagers.SimbaVideoViewManagerDelegate { *; }
-keep class com.facebook.react.viewmanagers.SimbaVideoViewManagerInterface { *; }
