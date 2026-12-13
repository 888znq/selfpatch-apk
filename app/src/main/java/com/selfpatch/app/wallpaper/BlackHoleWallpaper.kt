package com.selfpatch.app.wallpaper

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.*

private const val TAG = "SelfPatch"

private const val HOLE_VS = "attribute vec2 p;void main(){gl_Position=vec4(p,0.,1.);}"
private const val HOLE_FS = """
precision highp float;
uniform vec2 R;uniform float T,B,Y,P;
float h(vec2 p){return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453);}
float n(vec2 p){vec2 i=floor(p),f=fract(p);f=f*f*(3.-2.*f);
return mix(mix(h(i),h(i+vec2(1,0)),f.x),mix(h(i+vec2(0,1)),h(i+vec2(1,1)),f.x),f.y);}
void main(){
vec2 uv=(gl_FragCoord.xy-.5*R)/min(R.x,R.y);float q=length(uv);
uv+=.006*vec2(sin(uv.y*9.+T*.5),cos(uv.x*8.-T*.4));
vec3 p=17.*vec3(sin(Y)*cos(P),sin(P),cos(Y)*cos(P));
vec3 f=normalize(-p),r=normalize(cross(f,vec3(0,1,0))),u=cross(r,f);
vec3 d=normalize(f*1.4+r*uv.x+u*uv.y),c=vec3(0);float a=0.;
vec3 hv=cross(p,d);float h2=dot(hv,hv);
for(int i=0;i<110;i++){
 float r2=dot(p,p);if(r2<1.||r2>500.||a>.98)break;
 float dt=clamp(sqrt(r2)*.07,.03,1.);
 d+=-1.5*h2*p/pow(r2,2.5)*dt;vec3 np=p+d*dt;
 if(p.y*np.y<0.){
  vec3 x=mix(p,np,p.y/(p.y-np.y));float s=length(x.xz);
  if(s>2.6&&s<8.){
   float g=atan(x.z,x.x),w=g+5./s-T*.35;
   float k=n(vec2(s*4.5,0.))*.6+n(vec2(cos(w),sin(w))*3.+s*1.7)*.6;
   float al=clamp(smoothstep(2.6,3.2,s)*(1.-smoothstep(5.,8.,s))*k*1.25,0.,1.);
   float dop=1.+.45*dot(normalize(vec3(-x.z,0.,x.x)),normalize(d));
   vec3 col=mix(vec3(.36,.12,.04),vec3(.88,.55,.30),1.-smoothstep(2.8,6.5,s));
   c+=(1.-a)*al*col*dop;a+=(1.-a)*al;
  }
 }
 p=np;
}
if(dot(p,p)>100.){vec3 s=normalize(d);
 c+=(1.-a)*.3*step(.996,h(floor(vec2(atan(s.z,s.x),s.y)*90.)));}
c+=vec3(.5,.23,.08)*exp(-abs(q-.21)*20.)*.12;
if(B>0.){float w=exp(-pow((q-B*1.4)*5.,2.));
 c+=vec3(.85,.55,.32)*w*(1.-B);c=mix(c,vec3(.72,.44,.25),sin(B*3.14159)*.35);}
c=c/(1.+c*.55);c+=vec3(.031,.028,.026);c*=1.-.3*min(q*q,1.);
c+=(h(gl_FragCoord.xy+fract(T))-.5)*.028;
gl_FragColor=vec4(c,1.);}
"""
private const val QUAD_VS = "attribute vec2 p;attribute vec2 t;varying vec2 v;void main(){v=t;gl_Position=vec4(p,0.,1.);}"
private const val QUAD_FS = "precision mediump float;varying vec2 v;uniform sampler2D s;uniform float a;void main(){gl_FragColor=texture2D(s,v)*a;}"

class BlackHoleSetupActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pick = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).putExtra(
            WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
            ComponentName(this, BlackHoleWallpaper::class.java))
        runCatching { startActivity(pick) }
            .onFailure { startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)) }
        finish()
    }
}

class BlackHoleWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = Hole()

    private inner class Hole : Engine() {
        @Volatile private var running = false
        @Volatile private var swipe = 0.5f
        @Volatile private var feel = false
        private var w = 0
        private var h = 0
        private var thread: Thread? = null
        private var rumble: AudioTrack? = null
        private val vib by lazy { getSystemService(Context.VIBRATOR_SERVICE) as Vibrator }
        private val quadBuf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer()

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            stop()
            w = width
            h = height
            if (isVisible) start()
        }
        override fun onVisibilityChanged(visible: Boolean) { if (visible) start() else stop() }
        override fun onSurfaceDestroyed(holder: SurfaceHolder) { stop(); w = 0 }
        override fun onDestroy() { stop(); rumble?.release(); rumble = null; super.onDestroy() }
        override fun onOffsetsChanged(x: Float, y: Float, xs: Float, ys: Float, xp: Int, yp: Int) { swipe = x }
        override fun onCommand(action: String?, x: Int, y: Int, z: Int, extras: Bundle?, resultRequested: Boolean): Bundle? {
            if (action == WallpaperManager.COMMAND_TAP) {
                feel = !feel
                if (!feel) vib.cancel()
                sound()
            }
            return null
        }

        private fun start() {
            if (running || w == 0) return
            running = true
            thread = Thread({ runCatching { render() }.onFailure { Log.e(TAG, "blackhole wallpaper", it) } }, "BlackHole").apply { start() }
            sound()
        }

        private fun stop() {
            running = false
            thread?.join()
            thread = null
            rumble?.pause()
            vib.cancel()
        }

        private fun sound() {
            if (feel && running) (rumble ?: makeRumble().also { rumble = it }).play() else rumble?.pause()
        }

        private fun makeRumble(): AudioTrack {
            val rate = 22050
            val pcm = ShortArray(rate * 10) { i ->
                val t = 2.0 * PI * i / rate
                ((sin(t * 69.0) * .5 + sin(t * 69.6) * .5 + sin(t * 138.0) * .18) * .45 * 32767).toInt().toShort()
            }
            return AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
                .apply { write(pcm, 0, pcm.size); setLoopPoints(0, pcm.size, -1); setVolume(.36f) }
        }

        @Suppress("DEPRECATION")
        private fun buzz(vararg pattern: Long) {
            if (!feel) return
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
            if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createWaveform(pattern, -1), attrs)
            else vib.vibrate(pattern, -1)
        }

        private fun program(vs: String, fs: String): Int {
            val prog = GLES20.glCreateProgram()
            for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to vs, GLES20.GL_FRAGMENT_SHADER to fs)) {
                val sh = GLES20.glCreateShader(type)
                GLES20.glShaderSource(sh, src)
                GLES20.glCompileShader(sh)
                val log = GLES20.glGetShaderInfoLog(sh)
                if (log.isNotBlank()) Log.w(TAG, "shader: $log")
                GLES20.glAttachShader(prog, sh)
            }
            GLES20.glLinkProgram(prog)
            return prog
        }

        private fun texture(): Int {
            val id = IntArray(1)
            GLES20.glGenTextures(1, id, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            return id[0]
        }

        private fun sprite(emoji: String): Int {
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 72f; textAlign = Paint.Align.CENTER }
            c.drawText(emoji, 48f, 74f, paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
            paint.color = Color.argb(219, 176, 101, 55)
            c.drawPaint(paint)
            val id = texture()
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            return id
        }

        /** pts: pixel corners TL, TR, BL, BR */
        private fun quad(tex: Int, pts: FloatArray, alpha: Float, alphaLoc: Int, flip: Boolean = false) {
            quadBuf.position(0)
            for (i in 0 until 4) {
                quadBuf.put(pts[i * 2] / w * 2 - 1).put(1 - pts[i * 2 + 1] / h * 2)
                quadBuf.put((i % 2).toFloat()).put(if ((i < 2) != flip) 0f else 1f)
            }
            quadBuf.position(0)
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, quadBuf)
            quadBuf.position(2)
            GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, quadBuf)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glUniform1f(alphaLoc, alpha)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        private fun rect(l: Float, t: Float, r: Float, b: Float) = floatArrayOf(l, t, r, t, l, b, r, b)

        private fun render() {
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            EGL14.eglInitialize(dpy, ver, 0, ver, 1)
            val cfg = arrayOfNulls<EGLConfig>(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE),
                0, cfg, 0, 1, IntArray(1), 0)
            val ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            val surf = EGL14.eglCreateWindowSurface(dpy, cfg[0], surfaceHolder.surface, intArrayOf(EGL14.EGL_NONE), 0)
            try {
                EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
                draw { EGL14.eglSwapBuffers(dpy, surf) }
            } finally {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(dpy, surf)
                EGL14.eglDestroyContext(dpy, ctx)
            }
        }

        private fun draw(swap: () -> Unit) {
            val hole = program(HOLE_VS, HOLE_FS)
            val flat = program(QUAD_VS, QUAD_FS)
            GLES20.glBindAttribLocation(flat, 0, "p")
            GLES20.glBindAttribLocation(flat, 1, "t")
            GLES20.glLinkProgram(flat)
            val u = listOf("R", "T", "B", "Y", "P").map { GLES20.glGetUniformLocation(hole, it) }
            val alphaLoc = GLES20.glGetUniformLocation(flat, "a")
            val tri = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder()).asFloatBuffer()
            tri.put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)).position(0)
            GLES20.glEnableVertexAttribArray(0)
            GLES20.glEnableVertexAttribArray(1)

            // Ray-march at reduced size, then upscale
            val sw = (w * .45f).toInt()
            val sh = (h * .45f).toInt()
            val scene = texture()
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, sw, sh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            val fbo = IntArray(1)
            GLES20.glGenFramebuffers(1, fbo, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, scene, 0)

            val sprites = listOf("🦕", "🦖", "🌴", "🐊", "🦕", "🌋", "🦖", "🌿", "🐢").map { sprite(it) }
            val text = Bitmap.createBitmap(1024, 256, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(text)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
            val clockTex = texture()
            val m = Matrix()
            var shown = ""
            var sec = -1
            var banged = false

            while (running) {
                val began = SystemClock.elapsedRealtime()
                val now = System.currentTimeMillis()
                val e = (now % 76000L) / 1000.0
                val t = (now % 3600000L) / 1000f
                val left = max(0.0, 69.0 - e)
                val bang = if (e > 69.0) ((e - 69.0) / 7.0).toFloat() else 0f

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glViewport(0, 0, sw, sh)
                GLES20.glUseProgram(hole)
                GLES20.glVertexAttribPointer(GLES20.glGetAttribLocation(hole, "p"), 2, GLES20.GL_FLOAT, false, 0, tri)
                GLES20.glUniform2f(u[0], sw.toFloat(), sh.toFloat())
                GLES20.glUniform1f(u[1], t)
                GLES20.glUniform1f(u[2], bang)
                GLES20.glUniform1f(u[3], t * .03f + (swipe - .5f) * 1.2f)
                GLES20.glUniform1f(u[4], .11f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, w, h)
                GLES20.glUseProgram(flat)
                quad(scene, rect(0f, 0f, w.toFloat(), h.toFloat()), 1f, alphaLoc, true)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)

                val s = min(w, h).toFloat()
                val far = hypot(w.toFloat(), h.toFloat()) / 2
                sprites.forEachIndexed { i, tex ->
                    val ph = (t * .035f + i / 9f) % 1f
                    val k = 1 - ph
                    val rad = s * .14f + (far - s * .14f) * k + bang * far
                    val ang = i * 2.4f + ph * ph * 8
                    val dx = cos(ang) * rad
                    val dy = sin(ang) * rad * .65f
                    val alpha = min(1f, ph * 5) * ((hypot(dx, dy) - s * .19f) / (s * .15f)).coerceIn(0f, 1f)
                    val half = s * (.05f + .1f * k) / 2
                    val dir = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                    m.reset()
                    m.postRotate(-dir)
                    m.postScale(1 + ph * ph * 1.6f, 1 - ph * .6f)
                    m.postRotate(dir)
                    m.postTranslate(w / 2f + dx, h / 2f + dy)
                    val pts = rect(-half, -half, half, half)
                    m.mapPoints(pts)
                    quad(tex, pts, alpha, alphaLoc)
                }

                val time = if (bang > 0) "Big bang"
                    else String.format(Locale.US, "%02d:%04.1f", (left / 60).toInt(), left % 60)
                if (time != shown) {
                    shown = time
                    text.eraseColor(0)
                    paint.color = Color.rgb(217, 160, 102)
                    paint.textSize = 150f
                    canvas.drawText(time, 512f, 160f, paint)
                    paint.color = Color.rgb(138, 128, 121)
                    paint.textSize = 40f
                    canvas.drawText(if (bang > 0) "A new universe is forming" else "until the black hole explodes", 512f, 230f, paint)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, clockTex)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, text, 0)
                }
                val cw = s * .85f
                val top = h * .07f
                quad(clockTex, rect((w - cw) / 2, top, (w + cw) / 2, top + cw / 4), 1f, alphaLoc)
                swap()

                if (bang > 0) {
                    if (!banged) {
                        banged = true
                        buzz(0, 250, 90, 400, 90, 600)
                        rumble?.setVolume(1f)
                    }
                } else {
                    if (banged) { banged = false; rumble?.setVolume(.36f) }
                    val whole = ceil(left).toInt()
                    if (whole != sec) {
                        sec = whole
                        if (whole <= 10) buzz(0, 60) else if (whole % 3 == 0) buzz(0, 20)
                    }
                }
                Thread.sleep(max(1L, 33L - (SystemClock.elapsedRealtime() - began)))
            }
        }
    }
}
