import { registerIslandMounter } from "../runtime/islands";
import { mountCafeteriaPos } from "../islands/cafeteria-pos/CafeteriaPosIsland";

registerIslandMounter("cafeteria-pos", mountCafeteriaPos, "[data-caf-pos-root]");
