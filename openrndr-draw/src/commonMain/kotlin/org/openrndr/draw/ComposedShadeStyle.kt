package org.openrndr.draw

/**
 * The values of the members of a [ComposedShadeStyle] under their namespaced keys, `amount` of member 1 is
 * `s1_amount`. Reads and writes go to the members, so values changed on a member are used by the composition. Other
 * keys are values of the composition itself, kept in [own], such as the inputs that shade style filters set.
 *
 * The entries are a view of [own] and the maps of the members, iterating them does not copy the values. The
 * namespaced keys are kept, so that they are the same strings every time they are read.
 */
private class NamespacedValues<V : Any>(
    private val members: List<ShadeStyle>,
    private val select: (ShadeStyle) -> MutableMap<String, V>
) : AbstractMutableMap<String, V>() {
    private val own = mutableMapOf<String, V>()

    /** the namespaced keys of the members by their own keys */
    private val namespacedKeys = Array(members.size) { HashMap<String, String>() }

    private fun namespacedKey(index: Int, key: String): String =
        namespacedKeys[index].getOrPut(key) { namespaced(index, key) }

    private fun member(key: String): Pair<MutableMap<String, V>, String>? =
        memberKey(key, members.size)?.let { (index, name) -> select(members[index]) to name }

    override fun put(key: String, value: V): V? {
        val (map, name) = member(key) ?: return own.put(key, value)
        return map.put(name, value)
    }

    override fun remove(key: String): V? {
        val (map, name) = member(key) ?: return own.remove(key)
        return map.remove(name)
    }

    override fun get(key: String): V? = member(key)?.let { (map, name) -> map[name] } ?: own[key]

    override fun containsKey(key: String): Boolean = member(key)?.let { (map, name) -> map.containsKey(name) } ?: own.containsKey(key)

    override val size: Int
        get() {
            var size = own.size
            for (member in members) size += select(member).size
            return size
        }

    override fun isEmpty(): Boolean = size == 0

    override val entries: MutableSet<MutableMap.MutableEntry<String, V>> = object : AbstractMutableSet<MutableMap.MutableEntry<String, V>>() {
        override val size: Int get() = this@NamespacedValues.size

        override fun add(element: MutableMap.MutableEntry<String, V>): Boolean {
            put(element.key, element.value)
            return true
        }

        override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, V>> = object : MutableIterator<MutableMap.MutableEntry<String, V>> {
            /** -1 iterates [own], otherwise the index of the member */
            private var index = -1
            private var current: MutableIterator<MutableMap.MutableEntry<String, V>> = own.entries.iterator()

            override fun hasNext(): Boolean {
                while (!current.hasNext()) {
                    if (index + 1 >= members.size) return false
                    index++
                    current = select(members[index]).entries.iterator()
                }
                return true
            }

            override fun next(): MutableMap.MutableEntry<String, V> {
                if (!hasNext()) throw NoSuchElementException()
                val entry = current.next()
                if (index == -1) return entry
                val key = namespacedKey(index, entry.key)
                return object : MutableMap.MutableEntry<String, V> {
                    override val key: String get() = key
                    override val value: V get() = entry.value
                    override fun setValue(newValue: V): V = entry.setValue(newValue)
                }
            }

            override fun remove() = current.remove()
        }
    }
}

private fun namespace(index: Int) = "s${index}_"

/** the index of the member and the name of [key] when it is `s<index>_<name>` of one of [memberCount] members */
private fun memberKey(key: String, memberCount: Int): Pair<Int, String>? {
    if (key.length < 3 || key[0] != 's' || !key[1].isDigit()) return null
    val separator = key.indexOf('_')
    if (separator < 2) return null
    val index = key.substring(1, separator).toIntOrNull() ?: return null
    return if (index in 0 until memberCount) index to key.substring(separator + 1) else null
}
private fun namespaced(index: Int, name: String) = namespace(index) + name

/**
 * A shade style made of [members] that are applied in order, made with `a + b` or [composeShadeStyles]. Every member keeps its own namespace: its parameters,
 * buffers and images, and the functions, variables, structs and macros declared in its preambles are prefixed with
 * `s<index>_`, so members can use the same names, and the same shade style can be a member more than once. The
 * transforms of the members are applied in order, each in its own scope, `x_fill` and the other `x_` values flow
 * from one member to the next.
 *
 * Changes to the members are used by the composition: values of parameters directly, changes of structure when the
 * composition is drawn next.
 *
 * Parameters set on the composition itself are not namespaced, members read them under their own names when they do
 * not have a parameter with that name. Shade style filters set their fill and inputs this way.
 */
class ComposedShadeStyle(val members: List<ShadeStyle>) : ShadeStyle() {

    override var parameterValues: MutableMap<String, Any> = NamespacedValues(members) { it.parameterValues }

    override var bufferValues: MutableMap<String, Any> = NamespacedValues(members) { it.bufferValues }

    override val imageValues: MutableMap<String, Array<out ImageBinding>> = NamespacedValues(members) { it.imageValues }

    /** the name given to this composition, or the names of its members joined by `+` */
    override var name: String? = null
        get() = field ?: members.mapNotNull { it.name }.joinToString("+").ifEmpty { null }

    /** the structure versions of the members when the composition was last updated */
    private val memberVersions = LongArray(members.size) { -1L }

    override var dirty: Boolean
        get() {
            update()
            return super.dirty
        }
        set(value) {
            super.dirty = value
        }

    /** the structure version of the composition, which is updated first when the structure of a member changed */
    override val structureVersion: Long
        get() {
            update()
            return super.structureVersion
        }

    init {
        update()
    }

    /**
     * Generates the namespaced code and structure when the structure of a member changed
     */
    private fun update() {
        var changed = false
        for (i in members.indices) {
            val version = members[i].structureVersion
            if (version != memberVersions[i]) {
                memberVersions[i] = version
                changed = true
            }
        }
        if (!changed) return

        val vertexPreambles = mutableListOf<String>()
        val geometryPreambles = mutableListOf<String>()
        val fragmentPreambles = mutableListOf<String>()
        val vertexTransforms = mutableListOf<String>()
        val geometryTransforms = mutableListOf<String>()
        val fragmentTransforms = mutableListOf<String>()

        // the parameters of the composition itself are kept, the parameters of the members are made anew
        val ownTypes = parameterTypes.filterKeys { name -> memberKey(name, members.size) == null }
        parameterTypes.clear()
        parameterTypes.putAll(ownTypes)
        buffers.clear(); bufferTypes.clear(); bufferFlags.clear(); bufferAccess.clear()
        imageTypes.clear(); imageAccess.clear(); imageFlags.clear(); imageArrayLength.clear(); imageBindings.clear()
        outputs.clear()
        attributes.clear()

        for ((index, member) in members.withIndex()) {
            val preambles = listOfNotNull(member.vertexPreamble, member.geometryPreamble, member.fragmentPreamble)
            val renames = buildMap {
                // the built-in names a preamble declares again, as `layout(depth_less) out float gl_FragDepth;` does,
                // stay as they are
                for (name in preambles.flatMap { glslTopLevelNames(it) }) {
                    if (!name.startsWith("gl_")) put(name, namespaced(index, name))
                }
                for ((name, type) in member.parameterTypes) {
                    put("p_$name", "p_" + namespaced(index, name))
                    // array parameters, of types like "float, 4", define the size macro p_<name>_SIZE
                    if (',' in type) put("p_${name}_SIZE", "p_" + namespaced(index, name) + "_SIZE")
                }
                for (name in member.imageTypes.keys) put("p_$name", "p_" + namespaced(index, name))
                for (name in member.bufferTypes.keys + member.buffers.keys) put("b_$name", "b_" + namespaced(index, name))
            }
            member.vertexPreamble?.let { vertexPreambles.add(glslRename(it, renames)) }
            member.geometryPreamble?.let { geometryPreambles.add(glslRename(it, renames)) }
            member.fragmentPreamble?.let { fragmentPreambles.add(glslRename(it, renames)) }
            member.vertexTransform?.let { vertexTransforms.add(scope(glslRename(it, renames))) }
            member.geometryTransform?.let { geometryTransforms.add(scope(glslRename(it, renames))) }
            member.fragmentTransform?.let { fragmentTransforms.add(scope(glslRename(it, renames))) }

            for ((name, type) in member.parameterTypes) parameterTypes[namespaced(index, name)] = type
            for ((name, value) in member.buffers) buffers[namespaced(index, name)] = value
            for ((name, value) in member.bufferTypes) bufferTypes[namespaced(index, name)] = value
            for ((name, value) in member.bufferFlags) bufferFlags[namespaced(index, name)] = value
            for ((name, value) in member.bufferAccess) bufferAccess[namespaced(index, name)] = value
            for ((name, value) in member.imageTypes) imageTypes[namespaced(index, name)] = value
            for ((name, value) in member.imageAccess) imageAccess[namespaced(index, name)] = value
            for ((name, value) in member.imageFlags) imageFlags[namespaced(index, name)] = value
            for ((name, value) in member.imageArrayLength) imageArrayLength[namespaced(index, name)] = value
            for ((name, value) in member.imageBindings) imageBindings[namespaced(index, name)] = value
            // outputs are shared by the members, they write to the same render target attachments
            outputs.putAll(member.outputs)
            attributes.addAll(member.attributes)
        }

        vertexPreamble = vertexPreambles.joinOrNull()
        geometryPreamble = geometryPreambles.joinOrNull()
        fragmentPreamble = fragmentPreambles.joinOrNull()
        vertexTransform = vertexTransforms.joinOrNull()
        geometryTransform = geometryTransforms.joinOrNull()
        fragmentTransform = fragmentTransforms.joinOrNull()
        suppressDefaultOutput = members.any { it.suppressDefaultOutput }
        // libraries are shared by the members, they are not namespaced
        libraries = members.flatMap { it.libraries }
        extensions = members.flatMap { it.extensions }.distinct()
        super.dirty = true
    }
}

private fun scope(code: String) = "{\n$code\n}"

private fun List<String>.joinOrNull() = if (isEmpty()) null else joinToString("\n")

/**
 * Composes [styles] into a shade style that applies them in order, each in its own namespace
 * @see ComposedShadeStyle
 */
fun composeShadeStyles(vararg styles: ShadeStyle): ShadeStyle = ComposedShadeStyle(styles.toList())
