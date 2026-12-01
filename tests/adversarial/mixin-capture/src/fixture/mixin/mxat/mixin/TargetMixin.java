package mxat.mixin;

import mxat.app.Target;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The captured mixin. It only appends a marker, so the host's trace proves the mixin was really woven and re-applied;
 * the rounds that are refused/accepted are rounds of the host's own bytes (the layout gate judges those).
 */
@Mixin(Target.class)
public class TargetMixin {

	@Inject(method = "run", at = @At("RETURN"))
	private void onReturn(CallbackInfoReturnable<String> cir) {
		Target.TRACE.append("handler@RETURN;");
	}
}
