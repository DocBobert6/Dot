# Dot 0.1.0-phase1.7 — Phase 1: the picture was being erased before it was presented

The 1.6 bisection named the stage: Upload showed the test pattern, Invert showed charcoal. The invert pass itself was innocent. The charcoal surround clear never bound the screen's framebuffer, so it cleared whatever chain target was still bound from the previous pass — in the bisection, the stage target about to be drawn to the screen; in normal play, the final pass's input image, immediately before it was sampled. The chain has been drawing correctly and then erasing its own picture at the last step since Phase 1.1. This build binds the screen before clearing it, and a regression test pins that bind so it cannot go missing again. Nothing else in the chain changes, and every diagnostic from 1.4-1.6 stays in place for confirmation.

## Bug fixes

- Fixed the black screen: the charcoal surround clear was erasing the game image immediately before it was presented. The picture chain itself was drawing correctly all along.

## Maintenance

- Various bug fixes and stability improvements
