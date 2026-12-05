package mxat.r41.mixin;

import mxat.r41.app.PlainTarget;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Control 1's Mixin: same annotation, same injection point, same descriptor as the anonymous-class fixture, but the
 * handler body is a plain constant instead of an anonymous class instance. If this weaves and the other one does
 * not, the difference is the anonymous class, not the configuration.
 */
@Mixin(PlainTarget.class)
public class PlainTargetMixin {

	@Inject(method = "poke", at = @At("HEAD"), cancellable = true)
	private void r41$poke(CallbackInfoReturnable<String> cir) {
		cir.setReturnValue("hook-plain");
	}
}
