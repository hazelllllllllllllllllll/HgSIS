import { registerIslandMounter } from "../runtime/islands";
import {
  mountFlexWinAttendance,
  mountFlexWinCatalog,
  mountGridBoard,
} from "../islands/master-grid/MasterGridIsland";

registerIslandMounter("master-grid-board", mountGridBoard, "[data-mg-board]");
registerIslandMounter("flex-win-catalog", mountFlexWinCatalog, "[data-fw-catalog]");
registerIslandMounter("flex-win-attendance", mountFlexWinAttendance, "[data-fw-attendance]");
