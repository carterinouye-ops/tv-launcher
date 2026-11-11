package com.carter.glasslauncher.gl

import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Driver-scoped shader binaries, with normal compilation as a safe fallback. GL thread only. */
object GlShader {
    private const val TAG = "GlShader"
    private const val MAGIC = 0x474C5031
    private const val MAX_BINARY = 2 * 1024 * 1024
    private const val MAX_CACHE = 8L * 1024 * 1024
    @Volatile var cacheDirectory: File? = null

    private fun cacheFile(vertex: String, fragment: String): File? = runCatching {
        val directory = cacheDirectory ?: return null
        val formats = IntArray(1)
        GLES20.glGetIntegerv(GLES30.GL_NUM_PROGRAM_BINARY_FORMATS, formats, 0)
        if (formats[0] == 0) return null
        val driver = listOf(GLES20.GL_VENDOR,GLES20.GL_RENDERER,GLES20.GL_VERSION)
            .joinToString("|") { GLES20.glGetString(it).orEmpty() }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((driver+"\u0000"+vertex+"\u0000"+fragment).toByteArray())
        val digits="0123456789abcdef"
        val chars=CharArray(digest.size*2)
        for(i in digest.indices){val b=digest[i].toInt() and 255;chars[2*i]=digits[b ushr 4];chars[2*i+1]=digits[b and 15]}
        val hash=String(chars)
        if (!directory.isDirectory && !directory.mkdirs()) return null
        File(directory,"$hash.bin")
    }.getOrNull()

    private fun restore(file: File): Int {
        if (!file.isFile) return 0
        var program = 0
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                check(input.readInt()==MAGIC)
                val format=input.readInt();val length=input.readInt()
                check(length in 1..MAX_BINARY && file.length()==length.toLong()+12)
                val bytes=ByteArray(length);input.readFully(bytes)
                val data=ByteBuffer.allocateDirect(length).apply{put(bytes);position(0)}
                program=GLES20.glCreateProgram()
                GLES30.glProgramBinary(program,format,data,length)
                val linked=IntArray(1)
                GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,linked,0)
                check(linked[0]!=0)
            }
            // Eviction follows use, not creation date. Unchanged programs such as
            // the wallpaper must survive upgrades that add newer glass binaries.
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            program
        } catch (_: Exception) {
            if(program!=0)GLES20.glDeleteProgram(program)
            file.delete()
            // Rejected/corrupt binaries must not poison the normal compile fallback.
            repeat(8){if(GLES20.glGetError()==GLES20.GL_NO_ERROR)return@repeat}
            Log.i(TAG,"Cached program rejected; recompiling")
            0
        }
    }

    private fun persist(program: Int, file: File) {
        runCatching {
            val size=IntArray(1)
            GLES20.glGetProgramiv(program,GLES30.GL_PROGRAM_BINARY_LENGTH,size,0)
            if(size[0] !in 1..MAX_BINARY)return
            val data=ByteBuffer.allocateDirect(size[0])
            val length=IntArray(1);val format=IntArray(1)
            GLES30.glGetProgramBinary(program,size[0],length,0,format,0,data)
            if(length[0] !in 1..size[0])return
            val bytes=ByteArray(length[0]);data.position(0);data.get(bytes)
            val temporary=File(file.path+".tmp")
            try {
                DataOutputStream(temporary.outputStream().buffered()).use {
                    it.writeInt(MAGIC);it.writeInt(format[0]);it.writeInt(bytes.size);it.write(bytes)
                }
                check(temporary.renameTo(file))
            } finally { temporary.delete() }
            // Source/driver changes create new keys. Bound old binaries across upgrades.
            var bytesKept=0L
            file.parentFile?.listFiles{f->f.extension=="bin"}
                ?.sortedByDescending{it.lastModified()}?.forEachIndexed{index,entry->
                    if(index>=32 || bytesKept+entry.length()>MAX_CACHE)entry.delete()
                    else bytesKept+=entry.length()
                }
        }.onFailure { Log.i(TAG,"Program cache unavailable; retaining compiled program") }
    }

    fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val cached=cacheFile(vertexSrc,fragmentSrc)
        cached?.let { restore(it).takeIf { id->id!=0 }?.let { id->return id } }
        val vertex=compile(GLES20.GL_VERTEX_SHADER,vertexSrc)
        val fragment=compile(GLES20.GL_FRAGMENT_SHADER,fragmentSrc)
        if(vertex==0 || fragment==0){
            if(vertex!=0)GLES20.glDeleteShader(vertex)
            if(fragment!=0)GLES20.glDeleteShader(fragment)
            return 0
        }
        val program=GLES20.glCreateProgram()
        if(cached!=null)GLES30.glProgramParameteri(program,GLES30.GL_PROGRAM_BINARY_RETRIEVABLE_HINT,GLES20.GL_TRUE)
        GLES20.glAttachShader(program,vertex);GLES20.glAttachShader(program,fragment)
        GLES20.glLinkProgram(program)
        val status=IntArray(1)
        GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,status,0)
        GLES20.glDeleteShader(vertex);GLES20.glDeleteShader(fragment)
        if(status[0]==0){
            Log.e(TAG,"link failed: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program);return 0
        }
        if(cached!=null)persist(program,cached)
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader=GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader,source);GLES20.glCompileShader(shader)
        val status=IntArray(1)
        GLES20.glGetShaderiv(shader,GLES20.GL_COMPILE_STATUS,status,0)
        if(status[0]==0){
            Log.e(TAG,"compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader);return 0
        }
        return shader
    }
}
