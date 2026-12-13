package edu.cornell.cs.multilist.model

import java.io.IOException
import java.io.InputStream
import java.io.ObjectInputStream
import java.io.ObjectStreamClass

/**
 * Reads saved Multilist objects, resolving classes saved under the serial version IDs of earlier
 * releases and repairing objects saved before fields they now need existed.
 */
open class MLObjectInputStream @Throws(IOException::class) constructor(input: InputStream) : ObjectInputStream(input) {
    init {
        enableResolveObject(true)
    }

    @Throws(ClassNotFoundException::class, IOException::class)
    override fun resolveClass(oc: ObjectStreamClass): Class<*> = when (oc.serialVersionUID) {
        -1641355975895301388L -> Class.forName("multilist.v1.Item")
        6674947740041255296L -> Class.forName("multilist.v1.Model")
        8977719630296637624L -> Class.forName("edu.cornell.cs.multilist.model.Item")
        8560376537976534311L -> Class.forName("edu.cornell.cs.multilist.model.Model")
        -1520291420027734223L -> Class.forName("edu.cornell.cs.multilist.model.LocalItemDate")
        else -> super.resolveClass(oc)
    }

    /** Repair each object that needs it as soon as it has been read. */
    override fun resolveObject(obj: Any?): Any? {
        if (obj is Sharing.Subscription) obj.repairLegacy()
        return obj
    }
}
