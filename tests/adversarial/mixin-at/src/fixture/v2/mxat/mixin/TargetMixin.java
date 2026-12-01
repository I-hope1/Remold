package mxat.mixin;

import mxat.app.Target;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** v2 injection point: the same handler moved to {@code @At("HEAD")} - it must now run before anything else. */
@Mixin(Target.class)
public class TargetMixin {

	@Inject(method = "run", at = @At("HEAD"))
	private void onInjection(CallbackInfoReturnable<String> cir) {
		Target.TRACE.append("handler@HEAD;");
	}
}
