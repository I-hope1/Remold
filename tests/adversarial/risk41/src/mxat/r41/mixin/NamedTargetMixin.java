package mxat.r41.mixin;

import mxat.r41.app.NamedTarget;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * R41H: the handler uses a NAMED static inner class instead of an anonymous one, so the generated synthetic class
 * has a source-level name to carry. Everything else is identical to the anonymous fixture.
 */
@Mixin(NamedTarget.class)
public class NamedTargetMixin {

	/** A named inner class: the suffix Mixin can take from the source name. */
	public static final class NestedHandler {
		public String value() {
			return "hook-named";
		}
	}

	@Inject(method = "poke", at = @At("HEAD"), cancellable = true)
	private void r41$poke(CallbackInfoReturnable<String> cir) {
		cir.setReturnValue(new NestedHandler().value());
	}
}
