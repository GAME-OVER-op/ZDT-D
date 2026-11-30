package com.android.zdtd.service

fun main() {
  val available = AppUpdateUiState(remoteVersionCode = 100, releaseBuild = AppReleaseBuildUi(AppReleaseBuildStatus.PREPARING))
  val preparing = available.showAvailableApkUpdate()
  check(preparing.bannerVisible)
  val dismissed = preparing.dismissApkUpdateBanner()
  check(!dismissed.bannerVisible)
  check(!dismissed.showAvailableApkUpdate().bannerVisible) { "Restoring cached state reopened the dismissed APK banner" }
  val ready = dismissed.copy(releaseBuild = AppReleaseBuildUi(AppReleaseBuildStatus.READY)).showAvailableApkUpdate()
  check(!ready.bannerVisible && ready.releaseBuild.status == AppReleaseBuildStatus.READY)
  check(dismissed.copy(remoteVersionCode = 101).showAvailableApkUpdate().bannerVisible)
  val manuallyReopened = dismissed.showAvailableApkUpdate(manual = true)
  check(manuallyReopened.bannerVisible && manuallyReopened.showAvailableApkUpdate().bannerVisible)
  val unknown = available.copy(remoteVersionCode = null).showAvailableApkUpdate().dismissApkUpdateBanner()
  check(!unknown.showAvailableApkUpdate().bannerVisible)
  println("APK banner: resume, silent build completion, new version and manual checks passed")
}
