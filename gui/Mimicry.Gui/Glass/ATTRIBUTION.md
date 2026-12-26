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

Additional SkSL compatibility shims for SkiaSharp 2.88.9 (shaders unchanged otherwise):
- No built-in `smoothstep` -> scalar polyfill added to each shader that used it.
- No two-argument `atan(y, x)` -> `atan2` polyfill added.
- `int` uniforms are rejected by the 2.88 runtime-effect compiler -> `u_blurEdge` and
  `u_contourCount` are declared as `float` in LiquidGlassSingle.sksl, with the C# side
  supplying floats.
