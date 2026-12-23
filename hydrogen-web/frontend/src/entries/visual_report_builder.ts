import { registerIslandMounter } from "../runtime/islands";
import { mountVisualReportBuilder } from "../islands/visual-report-builder/VisualReportBuilderIsland";

registerIslandMounter("visual-report-builder", mountVisualReportBuilder);
