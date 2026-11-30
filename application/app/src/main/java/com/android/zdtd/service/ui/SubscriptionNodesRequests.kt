package com.android.zdtd.service.ui

/** A new token is required even when the same subscription is reopened. */
internal class SubscriptionNodesRequests {
  private var current: Any? = null

  fun begin(): Any = Any().also { current = it }

  fun dismiss() { current = null }

  fun accepts(request: Any): Boolean = current === request
}
