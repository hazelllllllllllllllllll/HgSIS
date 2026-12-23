import { registerIslandMounter } from "../runtime/islands";
import { mountSpedIepStudio } from "../islands/sped-iep-studio/SpedIepStudioIsland";

registerIslandMounter("sped-iep-studio", mountSpedIepStudio, "[data-sped-studio]");
