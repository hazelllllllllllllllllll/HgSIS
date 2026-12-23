import { registerIslandMounter } from "../runtime/islands";
import { mountSeatingChart } from "../islands/seating-chart/SeatingChartIsland";

registerIslandMounter("seating-chart", mountSeatingChart, "[data-seating-chart]");
