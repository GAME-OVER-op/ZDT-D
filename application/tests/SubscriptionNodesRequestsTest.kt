package com.android.zdtd.service.ui

fun main() {
  val requests = SubscriptionNodesRequests()
  val first = requests.begin()
  val second = requests.begin()
  check(requests.accepts(second))
  check(!requests.accepts(first)) { "Late results must not replace the current subscription's nodes" }
  requests.dismiss()
  check(!requests.accepts(second))
  val reopened = requests.begin()
  check(requests.accepts(reopened) && !requests.accepts(second))
  println("Subscription nodes: superseded, dismissed and reopened requests are isolated")
}
