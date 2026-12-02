# Repository workflow

For changes in this repository, follow this standard procedure:

1. Create a branch.
2. Implement the change.
3. Dispatch an independent review to an agent.
4. Fix any bugs found in review.
5. Bump version in gradle.properties using semantic versioning.
6. Push the branch and create a pull request.
7. Wait until CI is green.
8. Merge the pull request.
9. Observe the deployment pipeline.

# Kotlin style

- Avoid early returns; prefer expression-based control flow.
- Use functional programming techniques where they make the code clear.
- Guard conditions are fine with early returns
