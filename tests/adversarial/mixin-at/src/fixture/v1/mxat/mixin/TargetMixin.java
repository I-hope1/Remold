package mxat.mixin;

import mxat.app.Target;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** v1 injection point: {@code @At("RETURN")} - the handler runs after the body, right before the method returns. */
@Mixin(Target.class)
public class TargetMixin {

	@Inject(method = "run", at = @At("RETURN"))
	private void onInjection(CallbackInfoReturnable<String> cir) {
		Target.TRACE.append("handler@RETURN;");
	}
}
