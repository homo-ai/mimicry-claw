# Third-party attribution — Liquid Glass material

The glass optics shaders and the backdrop-capture / draw-operation code in this
folder are adapted from **LiquidGlassAvaloniaUI** by KaranocaVe.

- Source: https://github.com/KaranocaVe/LiquidGlassAvaloniaUI
- License: MIT (see LICENSE-LiquidGlassAvaloniaUI.txt)
- Optical model originally from: https://github.com/iyinchao/liquid-glass-studio

Local changes for Avalonia 11.2.3 + SkiaSharp 2.88.9:
- `SKRuntimeEffect.CreateShader` -> `SKRuntimeEffect.Create`
- `SKShader.CreateImage(..., SKSamplingOptions, matrix)` -> `(..., SKMatrix)` (2.88 has no sampling-options overload)
- `SKRuntimeEffect.ToShader(uniforms, children)` -> `ToShader(false, uniforms, children)`
- Removed the pooled blur engine (the Clear preset uses BlurRadius = 1, i.e. visually sharp).
- Backdrop invalidation is provided by redrawing every frame instead of Avalonia 12.2's
  `BackdropEffect` dirty-rect cache, because this project stays on Avalonia 11.2.3.
