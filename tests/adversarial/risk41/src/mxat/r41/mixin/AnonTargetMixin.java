package mxat.r41.mixin;

import java.util.function.Supplier;

import mxat.r41.app.AnonTarget;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The Mixin the platform weaves into {@link AnonTarget}. Its handler allocates an <b>anonymous inner class</b>: that
 * inner class belongs to the Mixin namespace, so Mixin must generate its bytes and the platform loader must define
 * it when the woven handler first resolves the name. That generated class is the one the production gate judges -
 * the whole point of this carrier is to make it exist in a real platform loader.
 */
@Mixin(AnonTarget.class)
public class AnonTargetMixin {

	@Inject(method = "poke", at = @At("HEAD"), cancellable = true)
	private void r41$poke(CallbackInfoReturnable<String> cir) {
		Supplier<String> anon = new Supplier<String>() {
			@Override
			public String get() {
				return "hook-anon";
			}
		};
		cir.setReturnValue(anon.get());
	}
}
