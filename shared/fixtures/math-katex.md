Rotate $$\mathbf{v}$$ by an angle:

```math
\mathbf{R}(\theta)=\begin{pmatrix}
\cos\theta & -\sin\theta \\[6pt]
\sin\theta & \cos\theta
\end{pmatrix}
```

```math
\begin{aligned}
\mathcal{S} &= \left\{x\in\mathbb{R}\mid \|x\|\le 1\right\} \\[6pt]
f(x) &= \begin{cases}
\alpha x & \text{if } x\in\mathcal{S} \\
\beta & \text{otherwise}
\end{cases}
\end{aligned}
```

```math
\hat{\theta}=\underset{\theta\in\mathcal{S}}{\operatorname{arg\,min}}\sum_{i=1}^{n}\left\|\mathbf{R}(\theta)\mathbf{v}_i-\mathbf{w}_i\right\|^2,\quad \mathbf{v}_i,\mathbf{w}_i\in\mathbb{R}^2
```
