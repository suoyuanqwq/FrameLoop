#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
mkdir -p "$out/android/graphics" "$out/android/media"
cat > "$out/android/graphics/PixelFormat.java" <<'JAVA'
package android.graphics; public class PixelFormat {public static final int RGBA_8888=1;}
JAVA
cat > "$out/android/graphics/Bitmap.java" <<'JAVA'
package android.graphics;
public class Bitmap {
 public enum Config { ARGB_8888 }
 private final int width,height; private final int[] colors;
 Bitmap(int w,int h){width=w;height=h;colors=new int[w*h];}
 public static Bitmap createBitmap(int w,int h,Config c){return new Bitmap(w,h);}
 public int getWidth(){return width;} public int getHeight(){return height;}
 public void recycle(){}
 public void setPixels(int[] c,int offset,int stride,int x,int y,int w,int h){
  for(int r=0;r<h;r++)for(int col=0;col<w;col++)colors[(y+r)*width+x+col]=c[offset+r*stride+col];
 }
 public int getPixel(int x,int y){return colors[y*width+x];}
}
JAVA
cat > "$out/android/media/Image.java" <<'JAVA'
package android.media; import java.nio.ByteBuffer;
public class Image {
 final int w,h,f; final Plane[] planes;
 public Image(int w,int h,int f,ByteBuffer bytes,int pixel,int row){this.w=w;this.h=h;this.f=f;planes=new Plane[]{new Plane(bytes,pixel,row)};}
 public int getWidth(){return w;} public int getHeight(){return h;} public int getFormat(){return f;} public Plane[] getPlanes(){return planes;}
 public static class Plane {final ByteBuffer b; final int p,r;Plane(ByteBuffer b,int p,int r){this.b=b;this.p=p;this.r=r;}
 public ByteBuffer getBuffer(){return b;} public int getPixelStride(){return p;} public int getRowStride(){return r;}}
}
JAVA
"${JAVAC_BIN:-javac}" --release 8 -Xlint:-options -encoding UTF-8 -d "$out/classes" \
 "$out/android/graphics/PixelFormat.java" "$out/android/graphics/Bitmap.java" "$out/android/media/Image.java" \
 "$root/app/src/main/java/com/maplecode/steadyrec/FrameImage.java" "$root/tests/FrameImageTest.java"
"${JAVA_BIN:-java}" -cp "$out/classes" com.maplecode.steadyrec.FrameImageTest
