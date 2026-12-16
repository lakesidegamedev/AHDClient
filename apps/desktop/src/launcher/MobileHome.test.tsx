/** @vitest-environment jsdom */
import { afterEach, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MobileHome } from "./MobileHome.js";

afterEach(cleanup);

const controls = { settings: null, account: null, briefing: null, ask: null, error: null };

it("offers sign-up, sign-in, and guest play from the signed-out home", () => {
  const { container } = render(<MobileHome {...controls} signedIn={false} onPlay={vi.fn()} />);
  expect(screen.getByRole("link", { name: "Create an account" }).getAttribute("href"))
    .toBe("https://ahousedividedgame.com/register");
  expect(screen.getByRole("link", { name: "Sign in" }).getAttribute("href"))
    .toBe("https://ahousedividedgame.com/login");
  expect(screen.getByRole("link", { name: (name) => name.startsWith("Explore the world") }).getAttribute("href"))
    .toBe("https://ahousedividedgame.com/world");
  expect(container.querySelector("canvas")).toBeNull();
});

it("opens the live game or an available sandbox for signed-in players", async () => {
  const onPlay = vi.fn();
  const onSandbox = vi.fn();
  render(<MobileHome {...controls} signedIn onPlay={onPlay} onSandbox={onSandbox} />);
  await userEvent.click(screen.getByRole("button", { name: "Play online" }));
  await userEvent.click(screen.getByRole("button", { name: "Enter sandbox" }));
  expect(onPlay).toHaveBeenCalledOnce();
  expect(onSandbox).toHaveBeenCalledOnce();
});
