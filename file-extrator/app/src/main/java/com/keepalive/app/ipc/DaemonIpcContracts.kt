package com.keepalive.app.ipc

import android.os.Bundle
import android.os.Message
import android.os.Messenger

object BrowserIpc {
    const val MSG_REGISTER_CLIENT = 1001
    const val MSG_UNREGISTER_CLIENT = 1002
    const val MSG_SET_UI_ATTACHED = 1003
    const val MSG_CREATE_TAB = 1004
    const val MSG_SELECT_TAB = 1005
    const val MSG_CLOSE_TAB = 1006
    const val MSG_LOAD_URL = 1007
    const val MSG_NAV_ACTION = 1008
    const val MSG_SET_KEEP_ALIVE = 1009
    const val MSG_SET_DESKTOP_MODE = 1010
    const val MSG_SET_JS_HEARTBEAT = 1011
    const val MSG_SET_PAUSED = 1012
    const val MSG_CLEAR_NETWORK_LOGS = 1013
    const val MSG_REQUEST_SNAPSHOT = 1014

    const val EVENT_SNAPSHOT = 2001
    const val EVENT_NETWORK_LOGS = 2002

    const val KEY_TAB_ID = "tab_id"
    const val KEY_URL = "url"
    const val KEY_BOOL = "flag"
    const val KEY_INT = "int_val"
    const val KEY_ACTION = "nav_action"
    const val KEY_SNAPSHOT_JSON = "snapshot_json"
    const val KEY_LOGS_JSON = "logs_json"

    const val NAV_BACK = "back"
    const val NAV_FORWARD = "forward"
    const val NAV_RELOAD = "reload"
    const val NAV_STOP = "stop"

    fun buildMessage(what: Int, replyTo: Messenger? = null, configure: Bundle.() -> Unit = {}): Message {
        return Message.obtain(null, what).apply {
            this.replyTo = replyTo
            data = Bundle().apply(configure)
        }
    }
}

object ExtractorIpc {
    const val MSG_REGISTER_CLIENT = 3001
    const val MSG_UNREGISTER_CLIENT = 3002
    const val MSG_RELOAD_RULES = 3003
    const val MSG_SCAN_ALL_NOW = 3004
    const val MSG_SCAN_RULE_NOW = 3005
    const val MSG_SET_PAUSED = 3006
    const val MSG_REQUEST_STATUS = 3007

    const val EVENT_STATUS = 4001

    const val KEY_RULE_ID = "rule_id"
    const val KEY_BOOL = "flag"
    const val KEY_STATUS_JSON = "status_json"

    fun buildMessage(what: Int, replyTo: Messenger? = null, configure: Bundle.() -> Unit = {}): Message {
        return Message.obtain(null, what).apply {
            this.replyTo = replyTo
            data = Bundle().apply(configure)
        }
    }
}
