import Combine
import Foundation
import UIKit

extension DockModel {
  private static let autoHideEnabledKey = "ahdDockAutoHideBars"
  private static let autoHideDelayKey = "ahdDockAutoHideDelaySeconds"

  func configureAutoHide(enabled: Bool, seconds: Double) {
    let delay = min(60, max(1, seconds.isFinite ? seconds : 4))
    UserDefaults.standard.set(enabled, forKey: Self.autoHideEnabledKey)
    UserDefaults.standard.set(delay, forKey: Self.autoHideDelayKey)
    autoHideBars = enabled
    autoHideDelay = delay
    if enabled && autoHidePageActive {
      showBarsNow()
      scheduleAutoHide()
    } else {
      showBarsNow()
    }
  }

  func setAutoHidePageActive(_ active: Bool) {
    autoHidePageActive = active
    if active && autoHideBars {
      showBarsNow()
      scheduleAutoHide()
    } else {
      showBarsNow()
    }
  }

  func noteScrollActivity() {
    guard autoHideBars, autoHidePageActive else { return }
    showBarsNow()
    scheduleAutoHide()
  }

  func showBarsNow() {
    autoHideWork?.cancel()
    autoHideWork = nil
    if barsHidden { barsHidden = false }
  }

  func scheduleAutoHide() {
    autoHideWork?.cancel()
    autoHideWork = nil
    guard autoHideBars, autoHidePageActive, !expanded else { return }
    let delay = autoHideDelay
    let work = DispatchWorkItem { [weak self] in
      guard let self, !self.expanded, self.autoHideBars, self.autoHidePageActive else { return }
      self.barsHidden = true
    }
    autoHideWork = work
    DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
  }
}
