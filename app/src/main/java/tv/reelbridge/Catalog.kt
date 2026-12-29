package tv.reelbridge

import java.util.Locale

private val videoExt = ("3g2 3gp 3gpp asf avi divx dv f4v flv h264 h265 hevc m1v m2t m2ts m2v m4v mkv mov mp4 mpe mpeg mpg mts mxf ogm ogv qt rm rmvb ts vob webm wmv wtv y4m").split(" ").toSet()
private val audioExt = ("aac ac3 aif aiff alac amr ape au caf dff dsf dts eac3 flac m4a m4b mka mp2 mp3 mpc oga ogg opus ra tak tta wav wave wma wv").split(" ").toSet()
private val subtitleExt = setOf("srt", "ass", "ssa", "vtt", "sub", "smi", "sbv", "ttml")
val RemoteFile.extension: String get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
val RemoteFile.isVideo: Boolean get() = !directory && extension in videoExt
val RemoteFile.isAudio: Boolean get() = !directory && extension in audioExt
val RemoteFile.isMedia: Boolean get() = isVideo || isAudio
val RemoteFile.isSubtitle: Boolean get() = !directory && extension in subtitleExt
// Only classify the filename here. Validate the package itself after an explicit user action.
val RemoteFile.isApk: Boolean get() = !directory && name.length > 4 && extension == "apk"
val RemoteFile.visibleByDefault: Boolean get() = directory || isMedia || isApk

// Compare numeric runs without converting potentially huge numbers to an integer.
internal fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i] in '0'..'9' && b[j] in '0'..'9') {
            val ai = i
            val bj = j
            while (i < a.length && a[i] in '0'..'9') i++
            while (j < b.length && b[j] in '0'..'9') j++
            val x = a.substring(ai, i).trimStart('0')
            val y = b.substring(bj, j).trimStart('0')
            if (x.length != y.length) return x.length.compareTo(y.length)
            if (x != y) return x.compareTo(y)
        } else {
            val diff = a[i++].lowercaseChar().compareTo(b[j++].lowercaseChar())
            if (diff != 0) return diff
        }
    }
    val diff = (a.length - i).compareTo(b.length - j)
    return if (diff != 0) diff else a.compareTo(b)
}

fun sortedFiles(files: List<RemoteFile>): List<RemoteFile> = files.sortedWith { a, b ->
    if (a.directory != b.directory) b.directory.compareTo(a.directory)
    else naturalCompare(a.name, b.name)
}
