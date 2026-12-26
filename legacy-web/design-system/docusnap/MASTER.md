# DocuSnap Design System (`ui-ux-pro-max`)

- **Style:** Minimalism & Swiss Style (Document Grey + Scan Blue)
- **Mode Support:** Light (default) | Dark
- **Typography:** `Inter, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif`

## Semantic Color Tokens (Light Mode)
```css
--color-primary: #1E293B;
--color-on-primary: #FFFFFF;
--color-secondary: #334155;
--color-on-secondary: #FFFFFF;
--color-accent: #2563EB;
--color-on-accent: #FFFFFF;
--color-background: #F8FAFC;
--color-foreground: #0F172A;
--color-card: #FFFFFF;
--color-card-foreground: #0F172A;
--color-muted: #F1F2F3;
--color-muted-foreground: #475569;
--color-border: #E4E5E7;
--color-destructive: #DC2626;
--color-on-destructive: #FFFFFF;
--color-ring: #1E293B;
```

## UX Checklist Applied
- Monochrome inline SVG icons (no emoji icons)
- `4.5:1` minimum text contrast on light & dark surfaces
- `>= 44px` touch targets on primary buttons and navigation; `>= 8px` gap between adjacent buttons
- Visible `:focus-visible` focus rings for keyboard navigation
- `@media (prefers-reduced-motion: reduce)` respected
- Responsive breakpoints verified for mobile (`< 520px`), tablet (`780px`), and desktop (`>= 960px`)
- Side-by-side source image & editable output on desktop/tablet
