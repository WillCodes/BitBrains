package org.willcodes.bitbrains.build.architecture

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

/** A method or field of a scanned class with the `ApiStatus` markers it carries. */
data class ScannedMember(val name: String, val descriptor: String, val access: Int, val markers: Set<String>)

/** A scanned class: binary name with `.` separators and `$` for nesting, access flags, markers and members. */
data class ScannedClass(val name: String, val access: Int, val markers: Set<String>, val members: List<ScannedMember>)

/**
 * Reads `org.jetbrains.annotations.ApiStatus` markers from class files with a minimal class-file parser,
 * and turns them into an [InternalApiList].
 *
 * Markers count on a class directly, through an enclosing class, and through the package's `package-info`.
 * Members are only listed for classes that are not internal as a whole. Private and synthetic members are skipped.
 */
object ApiStatusScanner {
    private const val ACC_PUBLIC = 0x0001
    private const val ACC_PRIVATE = 0x0002
    private const val ACC_SYNTHETIC = 0x1000
    private const val API_STATUS = "Lorg/jetbrains/annotations/ApiStatus$"

    fun scanJars(jars: Collection<File>): List<ScannedClass> = jars.sortedBy { it.name }.flatMap { jar ->
        ZipFile(jar).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF/") }
                .map { entry -> zip.getInputStream(entry).use { parse(it.readBytes()) } }
                .toList()
        }
    }

    fun buildList(classes: List<ScannedClass>, marker: String = "Internal"): InternalApiList {
        val packageMarkers = classes.filter { it.name.endsWith(".package-info") }
            .associate { it.name.removeSuffix(".package-info") to it.markers }
        val byName = classes.associateBy { it.name }
        val internalPackages = packageMarkers.filterValues { marker in it }.keys

        fun isMarked(cls: ScannedClass): Boolean {
            if (marker in cls.markers) return true
            if (internalPackages.contains(cls.name.substringBeforeLast('.', ""))) return true
            var outer = cls.name
            while (outer.contains('$')) {
                outer = outer.substringBeforeLast('$')
                if (byName[outer]?.markers?.contains(marker) == true) return true
            }
            return false
        }

        val visible = classes.filter {
            !it.name.endsWith(".package-info") &&
                it.access and ACC_PUBLIC != 0 && it.access and ACC_SYNTHETIC == 0 &&
                !it.name.split('$').drop(1).any { part -> part.firstOrNull()?.isDigit() == true }
        }
        val internalClasses = mutableSetOf<String>()
        val members = mutableSetOf<InternalApiList.MemberRef>()
        val overloads = mutableSetOf<String>()
        visible.forEach { cls ->
            val sourceName = cls.name.replace('$', '.')
            if (isMarked(cls)) {
                internalClasses += sourceName
                return@forEach
            }
            cls.members.filter { it.access and (ACC_PRIVATE or ACC_SYNTHETIC) == 0 }
                .groupBy { it.name }
                .forEach { (name, group) ->
                    val marked = group.filter { marker in it.markers }
                    when {
                        marked.isEmpty() -> Unit
                        marked.size == group.size -> members += InternalApiList.MemberRef(sourceName, name)
                        else -> marked.forEach { overloads += "$sourceName#$name${it.descriptor}" }
                    }
                }
        }
        return InternalApiList(internalClasses, members, overloads, internalPackages)
    }

    fun parse(bytes: ByteArray): ScannedClass {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == 0xCAFEBABE.toInt()) { "Not a class file" }
        input.readUnsignedShort()
        input.readUnsignedShort()
        val count = input.readUnsignedShort()
        val utf8 = arrayOfNulls<String>(count)
        val classNameIndex = IntArray(count)
        var i = 1
        while (i < count) {
            when (val tag = input.readUnsignedByte()) {
                1 -> utf8[i] = input.readUTF()
                3, 4 -> input.skipNBytes(4)
                5, 6 -> { input.skipNBytes(8); i++ }
                7 -> classNameIndex[i] = input.readUnsignedShort()
                8, 16, 19, 20 -> input.skipNBytes(2)
                9, 10, 11, 12, 17, 18 -> input.skipNBytes(4)
                15 -> input.skipNBytes(3)
                else -> error("Unknown constant pool tag $tag")
            }
            i++
        }
        val access = input.readUnsignedShort()
        val thisClass = utf8[classNameIndex[input.readUnsignedShort()]] ?: error("Missing class name")
        input.readUnsignedShort()
        input.skipNBytes(2L * input.readUnsignedShort())

        fun readMembers(): List<ScannedMember> = List(input.readUnsignedShort()) {
            val memberAccess = input.readUnsignedShort()
            val name = utf8[input.readUnsignedShort()].orEmpty()
            val descriptor = utf8[input.readUnsignedShort()].orEmpty()
            ScannedMember(name, descriptor, memberAccess, readAttributes(input, utf8))
        }
        val fields = readMembers()
        val methods = readMembers()
        val markers = readAttributes(input, utf8)
        return ScannedClass(thisClass.replace('/', '.'), access, markers, fields + methods)
    }

    private fun readAttributes(input: DataInputStream, utf8: Array<String?>): Set<String> {
        val markers = mutableSetOf<String>()
        repeat(input.readUnsignedShort()) {
            val name = utf8[input.readUnsignedShort()]
            val length = input.readInt()
            if (name == "RuntimeInvisibleAnnotations" || name == "RuntimeVisibleAnnotations") {
                repeat(input.readUnsignedShort()) {
                    val type = readAnnotation(input, utf8)
                    if (type.startsWith(API_STATUS)) markers += type.removePrefix(API_STATUS).removeSuffix(";")
                }
            } else {
                input.skipNBytes(length.toLong())
            }
        }
        return markers
    }

    private fun readAnnotation(input: DataInputStream, utf8: Array<String?>): String {
        val type = utf8[input.readUnsignedShort()].orEmpty()
        repeat(input.readUnsignedShort()) {
            input.readUnsignedShort()
            skipElementValue(input, utf8)
        }
        return type
    }

    private fun skipElementValue(input: DataInputStream, utf8: Array<String?>) {
        when (input.readUnsignedByte().toChar()) {
            'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> input.skipNBytes(2)
            'e' -> input.skipNBytes(4)
            '@' -> readAnnotation(input, utf8)
            '[' -> repeat(input.readUnsignedShort()) { skipElementValue(input, utf8) }
            else -> error("Unknown annotation element tag")
        }
    }
}
