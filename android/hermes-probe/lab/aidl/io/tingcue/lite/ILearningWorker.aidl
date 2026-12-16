// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite;
import io.tingcue.lite.ILearningBroker;
oneway interface ILearningWorker {
    void execute(String profile, String scope, String operation, String payload, ILearningBroker broker);
}
