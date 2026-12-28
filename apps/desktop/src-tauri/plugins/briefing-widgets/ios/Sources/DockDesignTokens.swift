import SwiftUI
import UIKit

/// Single design-token contract for AHDClient 2.15.0 on iOS.
///
/// Replaces generic Liquid Glass / heavy blur haze with layered tonal surfaces
/// derived directly from the active game `DockPalette` (Obsidian/Indigo by default),
/// crisp 1pt borders with a subtle top specular hairline, and tight restrained elevation.
enum DockSurfaceStyle: String, CaseIterable {
  case solid
  case translucent
}

enum DockDensity: String, CaseIterable {
  case comfortable
  case compact
}

enum DockClockStyle: String, CaseIterable {
  case chip
  case ring
}

enum DockDesign {
  static let dockRadius: CGFloat = 22
  static let topBarRadius: CGFloat = 20
  static let cardRadius: CGFloat = 14
  static let controlRadius: CGFloat = 10
  static let pillRadius: CGFloat = 999

  static let shadowRadius: CGFloat = 8
  static let shadowY: CGFloat = 4
  static let shadowOpacityDark: Double = 0.28
  static let shadowOpacityLight: Double = 0.12

  static func surfaceFill(palette: DockPalette, style: DockSurfaceStyle, reduceTransparency: Bool) -> Color {
    if reduceTransparency || style == .solid {
      return palette.base.opacity(palette.light ? 0.98 : 0.97)
    }
    return palette.base.opacity(palette.light ? 0.88 : 0.86)
  }

  static func topHighlight(palette: DockPalette) -> Color {
    palette.light ? Color.white.opacity(0.65) : Color.white.opacity(0.08)
  }

  static func outerStroke(palette: DockPalette) -> Color {
    palette.light ? palette.hairline.opacity(0.95) : palette.hairline.opacity(0.92)
  }

  static func shadowColor(palette: DockPalette) -> Color {
    Color.black.opacity(palette.light ? shadowOpacityLight : shadowOpacityDark)
  }

  static func elevatedUIColor(from palette: DockPalette) -> UIColor {
    palette.ui(palette.card).withAlphaComponent(palette.light ? 0.98 : 0.96)
  }

  static func rowMinHeight(density: DockDensity) -> CGFloat {
    density == .compact ? 42 : 48
  }
}

/// Sleek architectural surface modifier shared by dock, top bar, and floating cards.
struct SleekSurfaceModifier: ViewModifier {
  let palette: DockPalette
  let radius: CGFloat
  let style: DockSurfaceStyle
  let reduceTransparency: Bool

  func body(content: Content) -> some View {
    let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
    let fill = DockDesign.surfaceFill(palette: palette, style: style, reduceTransparency: reduceTransparency)
    let highlight = DockDesign.topHighlight(palette: palette)
    let stroke = DockDesign.outerStroke(palette: palette)
    content
      .background(shape.fill(fill))
      .overlay(
        shape.strokeBorder(
          LinearGradient(
            colors: [highlight, stroke.opacity(0.6), stroke],
            startPoint: .top,
            endPoint: .bottom
          ),
          lineWidth: 1
        )
      )
      .clipShape(shape)
      .shadow(
        color: DockDesign.shadowColor(palette: palette),
        radius: DockDesign.shadowRadius,
        x: 0,
        y: DockDesign.shadowY
      )
  }
}
