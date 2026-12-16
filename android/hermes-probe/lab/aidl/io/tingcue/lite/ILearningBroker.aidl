// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite;
interface ILearningBroker {
    String exchange(String request);
    void complete(String result);
}
