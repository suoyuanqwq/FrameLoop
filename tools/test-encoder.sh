#!/bin/sh
# Host-JVM capability/codec doubles: no device access and no real codec allocation.
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
src="$root/app/src/main/java/com/maplecode/steadyrec"
android_jar=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/platforms/android-34/android.jar}
[ -r "$android_jar" ] || android_jar=/workspace/sdk/android.jar
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
python3 - "$out" "$root" <<'PY'
import pathlib,sys,xml.etree.ElementTree as ET
out,root=map(pathlib.Path,sys.argv[1:])
def put(path,text):
 p=out/path;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(text)
keys={x.attrib['name'] for f in (root/'app/src/main/res/values').glob('strings*.xml') for x in ET.parse(f).getroot().findall('string')}
put('R.java','package com.maplecode.steadyrec; final class R { static final class string {'+''.join('static final int '+k+'='+str(i)+';' for i,k in enumerate(sorted(keys)))+'}}')
put('AppLanguage.java','package com.maplecode.steadyrec; final class AppLanguage { static String text(int id,Object... args) {return "resource:"+id;} }')
put('android/util/Range.java','package android.util; public class Range<T> { final T low,high; public Range(T l,T h){low=l;high=h;} public T getLower(){return low;} public T getUpper(){return high;} }')
put('android/util/Log.java','package android.util; public class Log {public static int d(String t,String m,Throwable e){return 0;} public static int w(String t,String m,Throwable e){return 0;} }')
put('android/view/Surface.java','package android.view; public class Surface {public void release(){}}')
put('android/media/MediaFormat.java','''package android.media; public class MediaFormat {
 public static final String KEY_COLOR_FORMAT="color",KEY_BIT_RATE="bps",KEY_BITRATE_MODE="mode",KEY_FRAME_RATE="fps",KEY_I_FRAME_INTERVAL="key",KEY_MAX_FPS_TO_ENCODER="limit",KEY_MAX_B_FRAMES="b",KEY_PRIORITY="priority";
 public int width,height; public String mime; public static MediaFormat createVideoFormat(String m,int w,int h){MediaFormat f=new MediaFormat();f.width=w;f.height=h;f.mime=m;return f;} public void setInteger(String k,int v){} public void setFloat(String k,float v){}
}''')
put('android/media/MediaCodecInfo.java','''package android.media;
import android.util.Range; import java.util.List;
public class MediaCodecInfo {
 public String name; public boolean hardware; public CodecCapabilities type;
 public MediaCodecInfo(String n,boolean h,VideoCapabilities v){name=n;hardware=h;type=new CodecCapabilities(v);}
 public String getName(){return name;} public boolean isHardwareAccelerated(){return hardware;} public boolean isEncoder(){return true;} public boolean isAlias(){return false;}
 public CodecCapabilities getCapabilitiesForType(String m){if(!m.equals("video/avc"))throw new IllegalArgumentException(); return type;}
 public static class CodecCapabilities { public static final int COLOR_FormatSurface=123; public int[] colorFormats={123}; VideoCapabilities v; public EncoderCapabilities encoder=new EncoderCapabilities(); CodecCapabilities(VideoCapabilities v){this.v=v;} public VideoCapabilities getVideoCapabilities(){return v;} public EncoderCapabilities getEncoderCapabilities(){return encoder;} }
 public static class EncoderCapabilities { public static final int BITRATE_MODE_CBR=2,BITRATE_MODE_VBR=1; public boolean cbr=true,vbr=true; public boolean isBitrateModeSupported(int m){return m==2?cbr:vbr;} }
 public static class VideoCapabilities {
  public int alignment=2,maxWidth=4096,maxHeight=4096,maxFps=60,minBps=500000,maxBps=160000000;
  public int getWidthAlignment(){return alignment;} public int getHeightAlignment(){return alignment;}
  public boolean areSizeAndRateSupported(int w,int h,double fps){return w<=maxWidth&&h<=maxHeight&&w%alignment==0&&h%alignment==0&&fps<=maxFps;}
  public Range<Integer> getBitrateRange(){return new Range<>(minBps,maxBps);} public List<PerformancePoint> getSupportedPerformancePoints(){return null;} public Range<Double> getAchievableFrameRatesFor(int w,int h){return null;}
  public static class PerformancePoint {public PerformancePoint(int w,int h,int f){} public boolean covers(PerformancePoint p){return false;}}
 }
}''')
put('android/media/MediaCodecList.java','''package android.media; public class MediaCodecList { public static final int REGULAR_CODECS=0; public static MediaCodecInfo[] infos; public static int reads; public MediaCodecList(int k){} public MediaCodecInfo[] getCodecInfos(){reads++;return infos;} }''')
put('android/media/MediaCodec.java','''package android.media; import android.view.Surface; import java.io.IOException;
public class MediaCodec { public static final int CONFIGURE_FLAG_ENCODE=1; public static int creations; public static String lastName,failName; public static MediaFormat lastFormat;
 public static MediaCodec createByCodecName(String name)throws IOException{creations++;lastName=name;if(name.equals(failName))throw new IOException("vendor configure failure");return new MediaCodec();}
 public void configure(MediaFormat f,Object a,Object b,int c){lastFormat=f;} public Surface createInputSurface(){return new Surface();} public void start(){} public void stop(){} public void release(){}
}''')
PY
"${JAVAC_BIN:-javac}" --release 8 -encoding UTF-8 -cp "$android_jar" -d "$out" \
    $(find "$out" -name '*.java') "$src/RecordingConfig.java" "$src/CapturePolicy.java" "$src/VideoEncoder.java" "$root/tests/EncoderPolicyTest.java"
"${JAVA_BIN:-java}" -cp "$out:$android_jar" com.maplecode.steadyrec.EncoderPolicyTest
