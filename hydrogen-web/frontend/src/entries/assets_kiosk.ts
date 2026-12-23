import { registerIslandMounter } from "../runtime/islands";
import { mountAssetsKiosk, mountDamageForm } from "../islands/assets-kiosk/AssetsKioskIsland";

registerIslandMounter("assets-damage-form", mountDamageForm, "[data-ast-damage-form]");
registerIslandMounter("assets-kiosk", mountAssetsKiosk, "[data-ast-kiosk]");
