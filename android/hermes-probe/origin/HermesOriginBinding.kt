// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Optional main source set with memory/data. Resolution never creates a grant or capture. */
internal class HermesOriginBinding : HermesOriginAuthority {
    override fun resolve(
        db: Library,
        sample: DeliverySample,
        anchor: String,
        role: String,
        epoch: Long,
        approved: MemoryVersion?,
    ) =
        if (approved == null) db.resolveStudyOrigin(sample, anchor, role, epoch)
        else db.resolveApprovedOrigin(sample, anchor, role, epoch, approved)
}
