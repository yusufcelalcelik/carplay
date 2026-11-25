package com.andrerinas.openheadunit.btstack.impl

import com.andrerinas.openheadunit.btstack.*

/** The factory the app finds either in its own APK or, newest build first, in a hot-loaded dex. */
class DefaultBtStackFactory : BtStackFactory {
    override fun create(transport: HciTransport, store: LinkKeyStore, config: BtDongleConfig, log: BtLog, listener: BtDongleListener): BtStack =
        BtDongleStack(transport, store, config, log, listener)
}
