import React from "react";
import ReactDOM from "react-dom/client";
import App from "./App";
import { APP_NAME, migrateLegacyStorage } from "./branding";
import "../src-tauri/web/aqua.css";
import "./styles.css";

document.title = APP_NAME;
migrateLegacyStorage();

ReactDOM.createRoot(document.getElementById("root") as HTMLElement).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>,
);
