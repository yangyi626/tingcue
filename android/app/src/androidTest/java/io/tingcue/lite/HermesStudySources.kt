// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Tests must compile and run against the real origin implementation in every build. */
internal interface StudySources {
    fun begin(db: Library, doc: String, pin: String)

    fun archive(db: Library, doc: String)

    fun grant(db: Library, doc: String, before: Long, turn: Long, revision: Long)

    companion object {
        fun requireNative(): StudySources = NativeStudySources()
    }
}
