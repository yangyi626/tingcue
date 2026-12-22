// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** The origin-dependent tests require the separate, real A integration source set. */
internal interface StudySources {
    fun connect()

    fun begin(db: Library, doc: String, pin: String)

    fun archive(db: Library, doc: String)

    fun grant(db: Library, doc: String, before: Long, turn: Long, revision: Long)

    companion object {
        fun requireNative(): StudySources =
            try {
                Class.forName("io.tingcue.lite.NativeStudySources")
                    .getDeclaredConstructor()
                    .newInstance() as StudySources
            } catch (e: ClassNotFoundException) {
                throw org.junit.AssumptionViolatedException(
                    "Missing A memory/data and Hermes tests/origin source sets",
                    e,
                )
            }
    }
}
